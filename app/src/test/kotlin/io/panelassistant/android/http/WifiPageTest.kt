package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageReply
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeWifiSetupPlatform
import io.panelassistant.android.control.WifiSetupController
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiPageTest {

    @Test fun wifiPageRefusesNonLoopbackPeersEvenWithRestApiOnAndStaysOutOfManageTable() {
        val platform = FakeWifiSetupPlatform(sdkInt = 28)
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            val lanPeer = "192.168.50.25"
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = lanPeer
                    }
                    fixture.server.mount(this) { lanPeer }
                }
                startApplication()
                assertTrue(
                    "/wifi must not register in ManageTable",
                    fixture.server.manageTable.names().none { it.contains("wifi", ignoreCase = true) },
                )
                val resp = client.get("/wifi")
                assertEquals(HttpStatusCode.Forbidden, resp.status)
                assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
                assertEquals("loopback_only", JSONObject(resp.bodyAsText()).getString("error"))
            }
        }
    }

    @Test fun loopbackWifiPageRendersScanAndJoinFormWithRestApiOffAndNoStaticIpInputs() {
        val platform = FakeWifiSetupPlatform(sdkInt = 29)
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("friendly_name")), "Test Panel"))
            activateManagedRestPolicy(fixture.config)
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }
                val resp = client.get("/wifi")
                assertEquals(HttpStatusCode.OK, resp.status)
                assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
                val html = resp.bodyAsText()
                assertTrue(html.contains("""id="wifi-back""""))
                assertTrue(html.contains("""id="wifi-form""""))
                assertTrue(html.contains("""id="wifi-network""""))
                assertTrue(html.contains("""id="wifi-scan""""))
                assertTrue(html.contains("""id="wifi-password""""))
                assertTrue(html.contains("""autocomplete="off""""))
                assertTrue(html.contains("""id="wifi-join""""))
                assertTrue(html.contains("""src="assets/configure-wifi.js""""))
                assertFalse("On-panel Wi-Fi page must be scan and join only (no static IP)", html.contains("static_ip", ignoreCase = true))
                assertFalse("On-panel Wi-Fi page must not expose gateway/subnet inputs", html.contains("gateway", ignoreCase = true))
            }
        }
    }

    @Test fun configureShowsWifiLinkOnlyOnLoopbackSupportedPanels() {
        fun fetchConfigure(peer: String, sdkInt: Int, enableRest: Boolean = false): String {
            var html = ""
            PaneldServerHttpFixture().use { fixture ->
                fixture.useWifiSetup(WifiSetupController(FakeWifiSetupPlatform(sdkInt = sdkInt)))
                fixture.enablePages()
                fixture.enableConfigurePage(false)
                if (enableRest) {
                    assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
                }
                testApplication {
                    application {
                        intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                            context.mutableOriginConnectionPoint.remoteAddress = peer
                        }
                        fixture.server.mount(this) { peer }
                    }
                    startApplication()
                    val resp = client.get("/configure") {
                        header(HttpHeaders.Cookie, "wiz_escape=1")
                    }
                    assertEquals(HttpStatusCode.OK, resp.status)
                    html = resp.bodyAsText()
                }
            }
            return html
        }

        // 1. Supported SDK (Android 9) on loopback -> link shown.
        assertTrue(
            "Loopback supported panel must show Wi-Fi link on /configure",
            fetchConfigure("127.0.0.1", sdkInt = 28).contains("""id="cfg-wifi-link""""),
        )
        // 2. Unsupported SDK (Android 11+) on loopback -> link hidden.
        assertFalse(
            "Unsupported SDK must not show Wi-Fi link on /configure",
            fetchConfigure("127.0.0.1", sdkInt = 30).contains("""id="cfg-wifi-link""""),
        )
        // 3. Supported SDK on LAN peer -> link hidden.
        assertFalse(
            "LAN browser must not see loopback-only Wi-Fi link on /configure",
            fetchConfigure("192.168.50.25", sdkInt = 28, enableRest = true).contains("""id="cfg-wifi-link""""),
        )
        // 4. Relayed/embedded sidebar view on supported SDK -> link hidden.
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(WifiSetupController(FakeWifiSetupPlatform(sdkInt = 28)))
            fixture.enablePages()
            fixture.enableConfigurePage(false)
            testApplication {
                application { fixture.mount(this) }
                startApplication()
                val answer = LinkedBlockingQueue<ManageReply>()
                fixture.door.manage(
                    UUID.randomUUID().toString(),
                    "page.configure",
                    JSONObject().put("embed", "v=1;theme=dark"),
                    CommandOrigin.user("0123456789abcdef0123456789abcdef").withConnection("relay-1"),
                ) { answer.put(it) }
                val reply = requireNotNull(answer.poll(20, TimeUnit.SECONDS))
                assertEquals("applied", reply.outcome)
                assertFalse(
                    "Embedded sidebar view must not see loopback-only Wi-Fi link on /configure",
                    (reply.result as String).contains("""id="cfg-wifi-link""""),
                )
            }
        }
    }
}
