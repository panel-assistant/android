package io.panelassistant.android

import android.content.Intent
import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import io.ktor.server.cio.CIO
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.http.ContentType
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.dashboard.AutoScopeVerification
import io.panelassistant.android.dashboard.EntityFilterProtocol
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: on a local Auto dashboard whose scope a live read has verified, an owner's pin or confirmed exclusion
 * sent through the panel's own Entities route leaves the dashboard admitted, and the rebuilt page subscribes with
 * the new list, before any fresh Home Assistant read lands.
 *
 * The whole owner path runs: the real service and its HTTP route, the learner's filter-change callback, the
 * service's dashboard reload and the real DashboardActivity. A loopback Home Assistant answers the version check,
 * serves a page that opens Home Assistant's socket and records the `subscribe_entities` the document-start filter
 * sends, and never answers an authentication, so no read can re-verify `Auto` while the test looks. The read that
 * verified the scope before the edit is recorded in-process, where a live resolution records it.
 *
 * On a WebView that cannot run the filter (the API 27 image) the renderer stops at a WebView-too-old screen; there
 * the test asserts the stage that follows admission instead of the learning screen, and the installed list is
 * asserted on the image that has the bridge. Dedicated runner: one fresh process and cleared data per method.
 */
@RunWith(AndroidJUnit4::class)
class EntityEditOnLiveDashboardInstrumentedTest {
    @Test fun aColdStartInstallsTheLearnedList() = onLiveDashboard { _, ha, ui ->
        // Without the bridge the page subscribes unfiltered; the control in onLiveDashboard has already proved the
        // renderer passed the hold there.
        if (ui.bridge) assertEquals(EntityFilterProtocol.normalize(listOf("light.office", "light.hall")), ha.lastSubscription())
    }

    @Test fun aPinKeepsTheDashboardAndInstallsTheNewList() = onLiveDashboard { config, ha, ui ->
        ui.afterEdit(ha, {
            edit(config, "/api/v1/dashboard/entities/override", JSONObject().put("entity_id", "sensor.extra").put("override", "pinned"))
        }) { "sensor.extra" in it }
    }

    @Test fun aConfirmedExclusionKeepsTheDashboardAndInstallsTheNewList() = onLiveDashboard { config, ha, ui ->
        ui.afterEdit(ha, {
            edit(
                config, "/api/v1/dashboard/entities/override",
                JSONObject().put("entity_id", "light.hall").put("override", "forced_exclude").put("force", true),
            )
        }) { "light.hall" !in it }
    }

    private class Ui(val device: UiDevice, val bridge: Boolean, val config: Config) {
        /** A screen the renderer reaches only once the learning hold has released it: the WebView it cannot use. */
        fun pastTheHold(): Boolean {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            return listOf(R.string.web_viewer_too_old_title, R.string.optimized_subscription_unavailable)
                .any { device.hasObject(By.text(context.getString(it))) }
        }

        fun windowText(): String = runCatching {
            ByteArrayOutputStream().also { device.dumpWindowHierarchy(it) }.toString("UTF-8")
                .let { Regex("text=\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.joinToString(" | ") }
        }.getOrDefault("(no window dump)")

        /**
         * Runs [edit] and checks what follows it. The subscription count is taken before the edit: the route asks for the
         * reload before it answers, so a fast reload can subscribe before the POST returns.
         */
        fun afterEdit(ha: FakeHa, edit: () -> Unit, accept: (List<String>) -> Boolean) {
            val before = ha.subscriptions.size
            edit()
            val stored = config.dashboardEntityFilterIds
            if (!bridge) {
                SystemClock.sleep(5_000)
                assertTrue(
                    "after the edit the renderer must pass the learning hold to its next stage; stored=$stored " +
                        "verified=${!AutoScopeVerification.unverified(config.homeDashboard)} window=${windowText()}",
                    pastTheHold(),
                )
                return
            }
            val deadline = SystemClock.uptimeMillis() + 20_000
            while (SystemClock.uptimeMillis() < deadline) {
                if (ha.subscriptions.size > before && accept(ha.lastSubscription())) break
                SystemClock.sleep(200)
            }
            assertTrue(
                "after the edit the rebuilt dashboard must subscribe with the new list; subscriptions=${ha.subscriptions} " +
                    "stored=$stored verified=${!AutoScopeVerification.unverified(config.homeDashboard)} " +
                    "authentications=${ha.authentications.size} window=${windowText()}",
                ha.subscriptions.size > before && accept(ha.lastSubscription()),
            )
            // An empty list is subscribed as the filter's one placeholder id, never as "everything".
            val expected = EntityFilterProtocol.normalize(stored).ifEmpty { listOf(EntityFilterProtocol.EMPTY_SUBSCRIPTION_ENTITY_ID) }
            assertEquals("the page subscribes with exactly the stored list", expected, ha.lastSubscription())
        }
    }

    private fun onLiveDashboard(check: (Config, FakeHa, Ui) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        device.executeShellCommand("settings put secure immersive_mode_confirmations confirmed")
        val context = instrumentation.targetContext
        assertTrue(
            "Dashboard network admission requires an active emulator network",
            context.getSystemService(ConnectivityManager::class.java).activeNetwork != null,
        )
        val config = Config(context)
        assertEquals("Runner must clear app data before every method", "", config.haUrl)
        FakeHa().use { ha ->
            assertTrue(config.setHaConnection(ha.url, "fixture-token"))
            config.setupIdentityConfirmed = true
            config.setupEntityFilterAnswered = true
            config.setupEverCompleted = true
            assertTrue(config.prefs.edit()
                .putString("home_dashboard", "")
                .putString("dashboard_entity_instance", "url-key")
                .putString("dashboard_entity_instance_origin", ha.url)
                .putString("dashboard_entity_dashboard_path", "/fixture-dash")
                .putBoolean("dashboard_entity_learning", true)
                .commit())
            config.migrateDashboardEntityDefaultResolver()
            assertTrue(config.commitDashboardEntitySubscription(true, listOf("light.office", "light.hall"), applied = true))
            config.clearDashboardEntityDefaultResolverRebootstrapPending()
            assertTrue(config.setHomeDashboardLaunchPathIfOwned(config.homeDashboardLaunchOwner(), "/fixture-dash"))
            assertTrue("fixture precondition", config.dashboardEntityFilterEnabled)
            assertTrue(config.builtInRendererReady())

            PaneldService.start(context)
            assertTrue("The panel's local HTTP server must listen", localServerListens(config.httpPort))
            // What a live resolution of the account default records; the loopback HA never answers one.
            AutoScopeVerification.markVerified(config.homeDashboard)
            val bridge = secureBridgeAdmission() == null
            ActivityScenario.launch<DashboardActivity>(
                Intent(Intent.ACTION_MAIN).setClass(context, DashboardActivity::class.java),
            ).use {
                val ui = Ui(device, bridge, config)
                if (bridge) {
                    val deadline = SystemClock.uptimeMillis() + 30_000
                    while (SystemClock.uptimeMillis() < deadline && ha.subscriptions.isEmpty()) SystemClock.sleep(200)
                    assertTrue(
                        "control: the cold start must reach the page; window=${ui.windowText()}",
                        ha.subscriptions.isNotEmpty(),
                    )
                } else {
                    val deadline = SystemClock.uptimeMillis() + 30_000
                    while (SystemClock.uptimeMillis() < deadline && !ui.pastTheHold()) SystemClock.sleep(200)
                    assertTrue("control: the cold start passes the hold; window=${ui.windowText()}", ui.pastTheHold())
                }
                check(config, ha, ui)
            }
        }
    }

    private fun edit(config: Config, path: String, body: JSONObject) {
        val c = URL("http://127.0.0.1:${config.httpPort}$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = c.responseCode
            val text = (if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty()
            assertEquals("the Entities route must accept the edit: $text", 200, code)
        } finally {
            c.disconnect()
        }
    }

    private fun localServerListens(port: Int): Boolean {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 500) }
                return true
            } catch (_: IOException) {
                SystemClock.sleep(200)
            }
        }
        return false
    }

    /** Answers the version check and serves the dashboard page; its socket never completes authentication. */
    private class FakeHa : AutoCloseable {
        val subscriptions = CopyOnWriteArrayList<List<String>>()
        val authentications = CopyOnWriteArrayList<String>()
        private val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                get("/api/config") { call.respondText("""{"version":"2026.12.1"}""", ContentType.Application.Json) }
                webSocket("/api/websocket") {
                    for (frame in incoming) {
                        val text = (frame as? Frame.Text)?.readText() ?: continue
                        val message = runCatching { JSONObject(text) }.getOrNull() ?: continue
                        when (message.optString("type")) {
                            "subscribe_entities" -> subscriptions += message.optJSONArray("entity_ids").toList()
                            "auth" -> authentications += text
                        }
                    }
                }
                get("{path...}") { call.respondText(PAGE, ContentType.Text.Html) }
            }
        }.start(wait = false)
        val url = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors() }.single().port}"

        fun lastSubscription(): List<String> = subscriptions.lastOrNull().orEmpty()

        override fun close() = server.stop(gracePeriodMillis = 500L, timeoutMillis = 2_000L)

        private fun JSONArray?.toList(): List<String> = this?.let { a -> (0 until a.length()).map(a::optString) }.orEmpty()

        companion object {
            const val PAGE = "<!doctype html><html><body><h1>Fixture dashboard</h1><script>" +
                "const s=new WebSocket(location.origin.replace('http','ws')+'/api/websocket');" +
                "s.onopen=()=>s.send(JSON.stringify({id:1,type:'subscribe_entities'}));" +
                "</script></body></html>"
        }
    }
}
