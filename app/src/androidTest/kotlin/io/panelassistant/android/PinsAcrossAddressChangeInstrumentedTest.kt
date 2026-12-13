package io.panelassistant.android

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import io.ktor.http.ContentType
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: a pin or exclusion edit never discards saved pins and exclusions it could not see. When the owner
 * saves another address for the same Home Assistant, its saved entries hide until the panel identifies that
 * instance again; edits sent through the Entities route in between are kept, and identification returns the saved
 * entries with those edits applied over them.
 *
 * The real service: the address goes through the configuration route, the edits through the Entities route, and
 * identification is the adoption the learner's discovery makes once mDNS ties the new address to the instance (a
 * loopback Home Assistant never answers the reads, so discovery stays paused until the test adopts). The raw row
 * and the effective entries are asserted together. Dedicated runner: one fresh process and cleared data per method.
 */
@RunWith(AndroidJUnit4::class)
class PinsAcrossAddressChangeInstrumentedTest {
    @Test fun editsDuringAnAddressChangeKeepTheSavedEntries() = onServedPanel { config, port ->
        val newUrl = "http://localhost:$port"
        saveAddress(config, newUrl)
        val legacy = EntityLearningProtocol.hash(EntityFilterProtocol.origin(newUrl))
        awaitTrue("the learner selects the new address's target") { config.dashboardEntityInstanceKey == legacy }
        assertEquals("the saved entries are hidden until identification", emptyMap<String, String>(), config.dashboardEntityOverrides)
        edit(config, JSONObject().put("entity_id", "sensor.new").put("override", "pinned"))
        edit(config, JSONObject().put("entity_id", "light.kept").put("override", "auto"))
        assertTrue(config.adoptDashboardEntityInstance(newUrl, "/", UUID, legacy, STABLE))
        assertEquals(
            "effective {light.gone=forced_exclude, sensor.new=pinned}; lines [+sensor.new, -light.gone]; owner $STABLE",
            describe(config),
        )
    }

    @Test fun controlAnEditWithoutAnAddressChange() = onServedPanel { config, _ ->
        edit(config, JSONObject().put("entity_id", "sensor.new").put("override", "pinned"))
        assertEquals(
            "effective {light.gone=forced_exclude, light.kept=pinned, sensor.new=pinned}; " +
                "lines [+light.kept, +sensor.new, -light.gone]; owner $STABLE",
            describe(config),
        )
    }

    /** The effective entries, the row's `+`/`-` lines Panel Assistant's handover reads, and the row's owner. */
    private fun describe(config: Config): String {
        val raw = config.prefs.getString("dashboard_entity_overrides", "").orEmpty()
        val lines = raw.lines().filter { it.startsWith('+') || it.startsWith('-') }.sortedBy { it.first() }
        val owner = dashboardEntityInstanceOf(config.prefs.getString("dashboard_entity_override_instance", "").orEmpty())
        return "effective ${config.dashboardEntityOverrides.toSortedMap()}; lines $lines; owner $owner"
    }

    private fun onServedPanel(check: (Config, Int) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(instrumentation)
        assertTrue(
            "This fixture requires a disposable emulator",
            listOf("ro.kernel.qemu", "ro.boot.qemu").any { device.executeShellCommand("getprop $it").trim() == "1" },
        )
        val context = instrumentation.targetContext
        val config = Config(context)
        assertEquals("Runner must clear app data before every method", "", config.haUrl)
        val ha = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            routing {
                get("/api/config") { call.respondText("""{"version":"2026.12.1"}""", ContentType.Application.Json) }
                get("{path...}") { call.respondText("<!doctype html><title>Fixture</title>", ContentType.Text.Html) }
            }
        }.start(wait = false)
        try {
            val port = runBlocking { ha.engine.resolvedConnectors() }.single().port
            val url = "http://127.0.0.1:$port"
            assertTrue(config.setHaConnection(url, "fixture-token"))
            config.setupIdentityConfirmed = true
            config.setupEntityFilterAnswered = true
            config.setupEverCompleted = true
            assertTrue(config.prefs.edit()
                .putString("home_dashboard", "")
                .putString("dashboard_entity_instance", STABLE)
                .putString("dashboard_entity_instance_origin", EntityFilterProtocol.origin(url))
                .putString("dashboard_entity_instance_uuid", UUID)
                .putString("dashboard_entity_dashboard_path", "/")
                .putBoolean("dashboard_entity_learning", true)
                .putString("dashboard_entity_overrides", "+light.kept\n-light.gone")
                .putString("dashboard_entity_override_instance", dashboardEntityTargetKey(STABLE, "/"))
                .commit())
            PaneldService.start(context)
            assertTrue("The panel's local HTTP server must listen", localServerListens(config.httpPort))
            awaitTrue("control: the saved entries are visible before any address change") {
                config.dashboardEntityOverrides == mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude")
            }
            check(config, port)
        } finally {
            ha.stop(gracePeriodMillis = 500L, timeoutMillis = 2_000L)
        }
    }

    /** The owner saves another address on the configuration page. */
    private fun saveAddress(config: Config, url: String) {
        val code = post(config, "/api/v1/config", "application/x-www-form-urlencoded", "ha_url=" + URLEncoder.encode(url, "UTF-8"))
        assertTrue("the configuration route must accept the address: ${code.second}", code.first < 400)
        assertEquals(url, config.haUrl)
    }

    private fun edit(config: Config, body: JSONObject) {
        val (code, text) = post(config, "/api/v1/dashboard/entities/override", "application/json", body.toString())
        assertEquals("the Entities route must accept the edit: $text", 200, code)
    }

    private fun post(config: Config, path: String, type: String, body: String): Pair<Int, String> {
        val c = URL("http://127.0.0.1:${config.httpPort}$path").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.setRequestProperty("Content-Type", type)
            c.outputStream.use { it.write(body.toByteArray()) }
            val code = c.responseCode
            return code to ((if (code < 400) c.inputStream else c.errorStream)?.bufferedReader()?.readText().orEmpty())
        } finally {
            c.disconnect()
        }
    }

    private fun awaitTrue(message: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 20_000
        while (SystemClock.uptimeMillis() < deadline && !condition()) SystemClock.sleep(100)
        assertTrue(message, condition())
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

    private companion object {
        const val UUID = "0f2b7c4a9d6e4b1f8a3c5e7d9b1a2c3d"
        val STABLE = EntityLearningProtocol.hash("ha-instance:$UUID")
    }
}
