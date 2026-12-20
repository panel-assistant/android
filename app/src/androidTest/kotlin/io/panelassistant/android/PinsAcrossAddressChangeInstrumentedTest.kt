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
import io.panelassistant.android.dashboard.EntityCatalogStore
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
 * Invariant: after one address change of the same Home Assistant, the saved pins and exclusions survive every owner
 * edit until the panel identifies that instance at the new address: an Entities edit, a bulk edit or an evidence
 * reset is refused while they are hidden and no scan has completed there, and identification shows them again.
 * Excludes another Home Assistant at the new address and a scan that completes without an identity, after which
 * edits apply as before (so a panel that can never identify its Home Assistant is not locked out).
 *
 * The real service: the address goes through the configuration route, edits through the Entities routes, and
 * identification is the adoption the learner's scan makes once mDNS ties the new address to the instance (a
 * loopback Home Assistant never answers the reads, so no scan completes until the test records one). The raw row
 * and the effective entries are asserted together. Dedicated runner: one fresh process and cleared data per method.
 */
@RunWith(AndroidJUnit4::class)
class PinsAcrossAddressChangeInstrumentedTest {
    @Test fun editsDuringAnAddressChangeWaitForIdentification() = onServedPanel(SAVED) { config, port ->
        val legacy = moveTo(config, "http://localhost:$port")
        assertEquals("the saved entries are hidden until identification", emptyMap<String, String>(), config.dashboardEntityOverrides)
        val refused = listOf(
            "a pin" to post(config, "/api/v1/dashboard/entities/override", JSON, pin("sensor.new").toString()),
            "a return to Automatic" to post(config, "/api/v1/dashboard/entities/override", JSON,
                JSONObject().put("entity_id", "light.kept").put("override", "auto").toString()),
            "a bulk edit" to post(config, "/api/v1/dashboard/entities/overrides", JSON,
                JSONObject().put("entity_ids", org.json.JSONArray(listOf("sensor.a", "sensor.b"))).put("override", "pinned").toString()),
            "an evidence reset" to post(config, "/api/v1/dashboard/entities/reset", JSON, JSONObject().put("confirm", true).toString()),
        ).filter { it.second.first != 409 || "confirms which Home Assistant" !in it.second.second }
            .map { "${it.first} answered ${it.second}" }
        assertEquals("every edit waits for identification", emptyList<String>(), refused)
        assertEquals("nothing was written: $SAVED; owner $STABLE", savedRow(config))
        assertTrue(config.adoptDashboardEntityInstance("http://localhost:$port", "/", UUID, legacy, STABLE))
        edit(config, pin("sensor.new"))
        assertEquals(
            "effective {light.gone=forced_exclude, light.kept=pinned, sensor.new=pinned}; " +
                "lines [+light.kept, +sensor.new, -light.gone]; owner $STABLE",
            describe(config),
        )
    }

    @Test fun aScanFromAnEarlierVisitDoesNotEndTheWait() = earlierScanWaits(stamp = 100L)

    /** The clock was set back since the earlier visit, so its scan carries a time after the address save. */
    @Test fun aScanStampedAheadOfTheClockDoesNotEndTheWait() = earlierScanWaits(stamp = System.currentTimeMillis() + 86_400_000L)

    /** The home dashboard moves during the wait to another dashboard the earlier visit had also scanned. */
    @Test fun aDashboardChangeDuringTheWaitStillWaits() = earlierScanWaits(stamp = 100L, paths = listOf("/", "/lovelace-kiosk")) { config ->
        val (code, text) = post(config, "/api/v1/config", "application/x-www-form-urlencoded", "home_dashboard=lovelace-kiosk")
        assertTrue("the configuration route must accept the dashboard: $text", code < 400)
    }

    /** The destination's catalogue holds a scan from an earlier visit, before the panel identified the instance there. */
    private fun earlierScanWaits(stamp: Long, paths: List<String> = listOf("/"), during: (Config) -> Unit = {}) =
        onServedPanel(SAVED) { config, port ->
        val url = "http://localhost:$port"
        val legacy = EntityLearningProtocol.hash(EntityFilterProtocol.origin(url))
        val store = EntityCatalogStore(InstrumentationRegistry.getInstrumentation().targetContext)
        for (path in paths) store.commitSync(
            legacy, path, emptyList(), emptyMap(), "{}", "fixture", emptySet(), emptyList(), "ok", stamp,
        )
        moveTo(config, url)
        during(config)
        val (code, text) = post(config, "/api/v1/dashboard/entities/override", JSON, pin("sensor.new").toString())
        assertTrue("the edit waits for identification: ($code, $text)", code == 409 && "confirms which Home Assistant" in text)
        assertEquals("nothing was written: $SAVED; owner $STABLE", savedRow(config))
    }

    @Test fun aCompletedScanWithoutAnIdentityEndsTheWait() = onServedPanel(SAVED) { config, port ->
        val legacy = moveTo(config, "http://localhost:$port")
        EntityCatalogStore(InstrumentationRegistry.getInstrumentation().targetContext).commitSync(
            legacy, "/", emptyList(), emptyMap(), "{}", "fixture", emptySet(), emptyList(), "ok", System.currentTimeMillis(),
        )
        edit(config, pin("sensor.new"))
        assertEquals(
            "effective {sensor.new=pinned}; lines [+sensor.new]; owner $legacy",
            describe(config),
        )
    }

    @Test fun controlNothingSavedDoesNotWait() = onServedPanel("") { config, port ->
        val legacy = moveTo(config, "http://localhost:$port")
        edit(config, pin("sensor.new"))
        assertEquals("effective {sensor.new=pinned}; lines [+sensor.new]; owner $legacy", describe(config))
    }

    @Test fun controlAnEditWithoutAnAddressChange() = onServedPanel(SAVED) { config, _ ->
        edit(config, pin("sensor.new"))
        assertEquals(
            "effective {light.gone=forced_exclude, light.kept=pinned, sensor.new=pinned}; " +
                "lines [+light.kept, +sensor.new, -light.gone]; owner $STABLE",
            describe(config),
        )
    }

    /** The owner saves another address for the same Home Assistant; returns the URL-derived key the learner selects. */
    private fun moveTo(config: Config, url: String): String {
        saveAddress(config, url)
        val legacy = EntityLearningProtocol.hash(EntityFilterProtocol.origin(url))
        awaitTrue("the learner selects the new address's target") { config.dashboardEntityInstanceKey == legacy }
        // Settled, so a refusal below comes from the forgotten scan rather than from the request still being open.
        awaitTrue("the learner settles the address save's request to forget earlier scans") {
            config.dashboardEntityScanResetPending == 0L
        }
        return legacy
    }

    private fun pin(id: String) = JSONObject().put("entity_id", id).put("override", "pinned")

    private fun savedRow(config: Config): String {
        val raw = config.prefs.getString("dashboard_entity_overrides", "").orEmpty()
        val owner = dashboardEntityInstanceOf(config.prefs.getString("dashboard_entity_override_instance", "").orEmpty())
        return "nothing was written: $raw; owner $owner"
    }

    /** The effective entries, the row's `+`/`-` lines Panel Assistant's handover reads, and the row's owner. */
    private fun describe(config: Config): String {
        val raw = config.prefs.getString("dashboard_entity_overrides", "").orEmpty()
        val lines = raw.lines().filter { it.startsWith('+') || it.startsWith('-') }.sortedBy { it.first() }
        val owner = dashboardEntityInstanceOf(config.prefs.getString("dashboard_entity_override_instance", "").orEmpty())
        return "effective ${config.dashboardEntityOverrides.toSortedMap()}; lines $lines; owner $owner"
    }

    private fun onServedPanel(saved: String, check: (Config, Int) -> Unit) {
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
                .putString("dashboard_entity_overrides", saved)
                .putString("dashboard_entity_override_instance", dashboardEntityTargetKey(STABLE, "/"))
                .commit())
            PaneldService.start(context)
            assertTrue("The panel's local HTTP server must listen", localServerListens(config.httpPort))
            awaitTrue("control: the saved entries are visible before any address change") {
                config.dashboardEntityOverrides == (if (saved.isEmpty()) emptyMap() else mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude"))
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
        const val SAVED = "+light.kept\n-light.gone"
        const val JSON = "application/json"
        const val UUID = "0f2b7c4a9d6e4b1f8a3c5e7d9b1a2c3d"
        val STABLE = EntityLearningProtocol.hash("ha-instance:$UUID")
    }
}
