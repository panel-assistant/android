package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.mutableOriginConnectionPoint
import io.ktor.server.testing.testApplication
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.FakeWifiSetupPlatform
import io.panelassistant.android.control.WifiConnectionObservation
import io.panelassistant.android.control.WifiRawScanEntry
import io.panelassistant.android.control.WifiSecurity
import io.panelassistant.android.control.WifiSetupController
import io.panelassistant.android.control.WifiSuggestionIdentity
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiRoutesTest {

    @Test fun nonLoopbackPeersAreRefusedEvenWhenRestApiIsEnabledAndRoutesStayOutOfManageTable() {
        val platform = FakeWifiSetupPlatform(sdkInt = 27)
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            assertTrue(fixture.config.commitRaw(requireNotNull(SettingsRegistry.spec("rest_api")), "true"))
            val lanPeer = "192.168.50.20"
            testApplication {
                application {
                    intercept(io.ktor.server.application.ApplicationCallPipeline.Setup) {
                        context.mutableOriginConnectionPoint.remoteAddress = lanPeer
                    }
                    fixture.server.mount(this) { lanPeer }
                }
                startApplication()
                assertTrue(
                    "Wi-Fi routes must not register in ManageTable",
                    fixture.server.manageTable.names().none { it.contains("wifi", ignoreCase = true) },
                )
                for (resp in listOf(
                    client.get("/api/v1/wifi/status"),
                    client.post("/api/v1/wifi/scan"),
                    client.post("/api/v1/wifi/join") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"ssid":"Home","security":"wpa2","password":"password123"}""")
                    },
                    client.post("/api/v1/wifi/forget") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"net_id":2}""")
                    },
                )) {
                    assertEquals(HttpStatusCode.Forbidden, resp.status)
                    assertEquals("no-store", resp.headers[HttpHeaders.CacheControl])
                    assertEquals("loopback_only", JSONObject(resp.bodyAsText()).getString("error"))
                }
            }
        }
        assertTrue(platform.addedRequests.isEmpty())
    }

    @Test fun loopbackEndpointsWorkWithRestApiOffNeverEchoPasswordsAndCleanUpOnStop() {
        val secret = "VerySecretWifiPass-42!"
        val platform = FakeWifiSetupPlatform(sdkInt = 27).apply {
            rawScans = listOf(WifiRawScanEntry("Home_IoT", -54, "[WPA2-PSK-CCMP][ESS]"))
        }
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            activateManagedRestPolicy(fixture.config)
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }

                val status0 = client.get("/api/v1/wifi/status")
                assertEquals(HttpStatusCode.OK, status0.status)
                assertEquals("no-store", status0.headers[HttpHeaders.CacheControl])
                val statusJson = JSONObject(status0.bodyAsText())
                assertTrue(statusJson.getBoolean("supported"))
                assertEquals(27, statusJson.getInt("sdk"))
                assertEquals(listOf("open", "wpa2"), (0 until statusJson.getJSONArray("securities").length()).map {
                    statusJson.getJSONArray("securities").getString(it)
                })

                val scanResp = client.post("/api/v1/wifi/scan")
                assertEquals(HttpStatusCode.OK, scanResp.status)
                assertEquals("no-store", scanResp.headers[HttpHeaders.CacheControl])
                val scanJson = JSONObject(scanResp.bodyAsText())
                assertTrue(scanJson.getBoolean("ok"))
                assertEquals("Home_IoT", scanJson.getJSONArray("networks").getJSONObject(0).getString("ssid"))

                val joinResp = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ssid":"Home_IoT","security":"wpa2","password":"$secret","hidden":false}""")
                }
                assertEquals(HttpStatusCode.OK, joinResp.status)
                val joinBody = joinResp.bodyAsText()
                assertFalse("Response must never contain password", joinBody.contains(secret))
                val joinJson = JSONObject(joinBody)
                assertTrue(joinJson.getBoolean("ok"))
                assertEquals(2, joinJson.getInt("net_id"))
                assertTrue(joinJson.getBoolean("added"))

                // Trigger auth error, verify status reports wrong_password, then forget owned ID.
                platform.lastAuthCallback?.invoke()
                val errStatus = client.get("/api/v1/wifi/status?net_id=2")
                assertEquals(HttpStatusCode.OK, errStatus.status)
                assertTrue(JSONObject(errStatus.bodyAsText()).getBoolean("wrong_password"))

                // Pre-existing network ID is refused with 403; missing/null net_id on legacy stays 400.
                val denyPreExisting = client.post("/api/v1/wifi/forget") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"net_id":0}""")
                }
                assertEquals(HttpStatusCode.Forbidden, denyPreExisting.status)
                assertEquals(
                    HttpStatusCode.BadRequest,
                    client.post("/api/v1/wifi/forget") {
                        contentType(ContentType.Application.Json)
                        setBody("""{}""")
                    }.status,
                )

                val forgetResp = client.post("/api/v1/wifi/forget") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"net_id":2}""")
                }
                assertEquals(HttpStatusCode.OK, forgetResp.status)
                assertEquals(listOf(2), platform.removedNetIds)

                // Invalid payload and oversized payload fail closed without echoing secret.
                val badResp = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ssid":"Home","security":"wpa2","password":"$secret","extra":1}""")
                }
                assertEquals(HttpStatusCode.BadRequest, badResp.status)
                assertFalse(badResp.bodyAsText().contains(secret))

                val hugeResp = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody(" ".repeat(5000))
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, hugeResp.status)

                // Start a second join so monitor is active, then prove controller close releases it.
                platform.observation = WifiConnectionObservation(true, "SCANNING", null, -1)
                val join2 = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ssid":"Home_IoT","security":"open"}""")
                }
                assertEquals(HttpStatusCode.OK, join2.status)
                assertEquals(1, platform.activeMonitors)
                controller.close()
                assertEquals(0, platform.activeMonitors)
            }
        }
    }

    @Test fun android9LoopbackRouteSupportsThrottledScanAndRedactedStatus() {
        val platform = FakeWifiSetupPlatform(sdkInt = 28).apply {
            startScanResult = false
            rawScans = listOf(WifiRawScanEntry("PieNet", -55, "[WPA2-PSK-CCMP][ESS]"))
        }
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }
                val st = client.get("/api/v1/wifi/status")
                assertEquals(HttpStatusCode.OK, st.status)
                val stJson = JSONObject(st.bodyAsText())
                assertTrue(stJson.getBoolean("supported"))
                assertEquals(28, stJson.getInt("sdk"))

                val scan = client.post("/api/v1/wifi/scan")
                assertEquals(HttpStatusCode.OK, scan.status)
                val scanJson = JSONObject(scan.bodyAsText())
                assertTrue(scanJson.getBoolean("ok"))
                assertEquals("PieNet", scanJson.getJSONArray("networks").getJSONObject(0).getString("ssid"))

                val join = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ssid":"PieNet","security":"wpa2","password":"pie-secret-1"}""")
                }
                assertEquals(HttpStatusCode.OK, join.status)
                val joinJson = JSONObject(join.bodyAsText())
                assertTrue(joinJson.getBoolean("ok"))
                assertTrue(joinJson.getBoolean("added"))
                val netId = joinJson.getInt("net_id")

                platform.observation = WifiConnectionObservation(true, "COMPLETED", "<unknown ssid>", netId)
                val done = JSONObject(client.get("/api/v1/wifi/status?net_id=$netId").bodyAsText())
                assertTrue(done.getBoolean("connected"))
                assertTrue(done.isNull("connected_ssid"))
                assertEquals(netId, done.getInt("connected_net_id"))
            }
        }
    }

    @Test fun android10LoopbackRouteUsesSuggestionModeAndForgetsSessionOwnedSuggestion() {
        val secret = "Android10Secret!99"
        val platform = FakeWifiSetupPlatform(sdkInt = 29).apply {
            rawScans = listOf(WifiRawScanEntry("QNet", -50, "[WPA3-SAE+CCMP][ESS]"))
        }
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }
                val st = JSONObject(client.get("/api/v1/wifi/status").bodyAsText())
                assertTrue(st.getBoolean("supported"))
                assertEquals(29, st.getInt("sdk"))
                assertEquals(
                    listOf("open", "owe", "wpa2", "wpa3"),
                    (0 until st.getJSONArray("securities").length()).map { st.getJSONArray("securities").getString(it) },
                )

                val joinResp = client.post("/api/v1/wifi/join") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"ssid":"QNet","security":"wpa3","password":"$secret","hidden":true}""")
                }
                assertEquals(HttpStatusCode.OK, joinResp.status)
                val joinBody = joinResp.bodyAsText()
                assertFalse(joinBody.contains(secret))
                val joinJson = JSONObject(joinBody)
                assertTrue(joinJson.getBoolean("ok"))
                assertEquals("suggestion", joinJson.getString("mode"))
                assertTrue(joinJson.isNull("net_id"))
                assertTrue(joinJson.getBoolean("added"))

                // Integer net_id on suggestion mode is refused with 403.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/v1/wifi/forget") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"net_id":0}""")
                    }.status,
                )

                // Empty body forgets ONLY the active suggestion cleanly.
                val forgetResp = client.post("/api/v1/wifi/forget") {
                    contentType(ContentType.Application.Json)
                    setBody("""{}""")
                }
                assertEquals(HttpStatusCode.OK, forgetResp.status)
                assertEquals(
                    listOf(WifiSuggestionIdentity("QNet", WifiSecurity.WPA3)),
                    platform.removedSuggestionIdentities,
                )

                // Second forget returns 403 not_owned.
                assertEquals(
                    HttpStatusCode.Forbidden,
                    client.post("/api/v1/wifi/forget") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"net_id":null}""")
                    }.status,
                )
            }
        }
    }

    @Test fun unsupportedAndroidVersionAnswersSupportedFalseAnd501ForMutations() {
        val platform = FakeWifiSetupPlatform(sdkInt = 30)
        val controller = WifiSetupController(platform)
        PaneldServerHttpFixture().use { fixture ->
            fixture.useWifiSetup(controller)
            testApplication {
                application { fixture.server.mount(this) { "127.0.0.1" } }
                val st = client.get("/api/v1/wifi/status")
                assertEquals(HttpStatusCode.OK, st.status)
                assertFalse(JSONObject(st.bodyAsText()).getBoolean("supported"))

                assertEquals(HttpStatusCode.NotImplemented, client.post("/api/v1/wifi/scan").status)
                assertEquals(
                    HttpStatusCode.NotImplemented,
                    client.post("/api/v1/wifi/join") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"ssid":"Home","security":"open"}""")
                    }.status,
                )
                assertEquals(
                    HttpStatusCode.NotImplemented,
                    client.post("/api/v1/wifi/forget") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"net_id":2}""")
                    }.status,
                )
            }
        }
    }
}
