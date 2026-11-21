package io.panelassistant.android.http

import io.panelassistant.android.Config
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareLedger
import io.panelassistant.android.platform.VendorSoftwareMonitor
import io.panelassistant.android.platform.VendorSoftwareState
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.util.WebViewObservation
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorSoftwareStatusHttpTest {
    @Test fun `LAN status redacts package identities in metadata that authenticated status retains`() {
        val retiredPackage = "com.private.vendor.retired"
        val previousPackage = "com.private.vendor.previous"
        val currentPackage = "com.private.vendor.current"
        val profile = object : DeviceProfile by fakeProfile(id = currentPackage) {
            override val vendorHomePackages = setOf(previousPackage, currentPackage)
        }
        val previousVersion = "2.0 $retiredPackage"
        val currentVersion = "2.1 $previousPackage"
        val retired = VendorIdentity("vendor/product:11/build0", VendorApp(retiredPackage, "vendor_home", "1.0", 19, null))
        val previous = VendorIdentity("vendor/product:11/build1", VendorApp(previousPackage, "vendor_home", previousVersion, 20, null))
        val current = VendorIdentity("vendor/product:11/build2", VendorApp(currentPackage, "device_owner", currentVersion, 21, 100L))
        var observed = retired
        PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
            fixture.configureVendorStatus(profile)
            VendorReportStore(fixture).use { vendorStore ->
                val monitor = VendorSoftwareMonitor(
                    store = vendorStore.store,
                    read = { observed },
                    checks = { mapOf("home" to "ok", "profile" to if (observed == previous) "normal-profile" else profile.id) },
                    now = { 500L },
                    log = {},
                )
                testApplication {
                    application { fixture.mount(this) }
                    checkNotNull(monitor.observe())
                    val initial = JSONObject(client.get("/api/v1/status").bodyAsText())
                        .getJSONObject("panel_assistant_hardware").getJSONObject("vendor_software")
                    assertEquals("1.0", initial.getString("version_name"))

                    observed = previous
                    checkNotNull(monitor.observe())
                    val firstChange = JSONObject(client.get("/api/v1/status").bodyAsText())
                        .getJSONObject("panel_assistant_hardware").getJSONObject("vendor_change")
                    assertEquals("normal-profile", firstChange.getJSONObject("checks").getString("profile"))

                    observed = current
                    checkNotNull(monitor.observe())
                    val savedRecord = checkNotNull(vendorStore.store.load())
                    val savedState = checkNotNull(VendorSoftwareLedger.decode(savedRecord))
                    assertEquals(current, savedState.baseline)
                    assertEquals(retired, savedState.transitions.first().from)
                    assertEquals(previous, savedState.transitions.last().from)
                    assertEquals(currentPackage, savedState.transitions.last().checks?.get("profile"))
                    val response = client.get("/api/v1/status")
                    assertEquals(HttpStatusCode.OK, response.status)
                    val raw = response.bodyAsText()
                    val publicStatus = JSONObject(raw)
                    val hardware = publicStatus.getJSONObject("panel_assistant_hardware")
                    val webView = publicStatus.getJSONObject("webview")
                    val change = hardware.getJSONObject("vendor_change")
                    val baseline = hardware.getJSONObject("vendor_software")
                    val from = change.getJSONObject("from").getJSONObject("vendor")
                    val to = change.getJSONObject("to").getJSONObject("vendor")
                    for (packageName in listOf(retiredPackage, previousPackage, currentPackage)) {
                        assertFalse("LAN status disclosed $packageName: $raw", raw.contains(packageName))
                    }
                    assertTrue(webView.has("profile_id"))
                    for (app in listOf(baseline, from, to)) assertFalse(app.has("package"))
                    assertEquals("device_owner", baseline.getString("role"))
                    assertTrue(baseline.has("version_name") && baseline.isNull("version_name"))
                    assertEquals(21L, baseline.getLong("version_code"))
                    assertEquals(100L, baseline.getLong("updated_at"))
                    assertEquals("vendor_home", from.getString("role"))
                    assertTrue(from.has("version_name") && from.isNull("version_name"))
                    assertEquals(20L, from.getLong("version_code"))
                    assertTrue(to.has("version_name") && to.isNull("version_name"))
                    assertEquals(21L, to.getLong("version_code"))
                    assertEquals(previous.fingerprint, change.getJSONObject("from").getString("fingerprint"))
                    assertEquals(current.fingerprint, change.getJSONObject("to").getString("fingerprint"))
                    assertEquals(500L, change.getLong("at"))
                    assertEquals("ok", change.getJSONObject("checks").getString("home"))

                    for (status in authenticatedStatuses(fixture)) {
                        assertEquals(profile.id, status.getJSONObject("webview").getString("profile_id"))
                        val privateHardware = status.getJSONObject("panel_assistant_hardware")
                        val privateChange = privateHardware.getJSONObject("vendor_change")
                        val privateFrom = privateChange.getJSONObject("from").getJSONObject("vendor")
                        val privateTo = privateChange.getJSONObject("to").getJSONObject("vendor")
                        val privateBaseline = privateHardware.getJSONObject("vendor_software")
                        assertEquals(currentPackage, privateBaseline.getString("package"))
                        assertEquals(currentVersion, privateBaseline.getString("version_name"))
                        assertEquals(previousPackage, privateFrom.getString("package"))
                        assertEquals(previousVersion, privateFrom.getString("version_name"))
                        assertEquals(currentPackage, privateTo.getString("package"))
                        assertEquals(currentVersion, privateTo.getString("version_name"))
                        assertEquals(currentPackage, privateChange.getJSONObject("checks").getString("profile"))
                    }
                    assertEquals(savedRecord, vendorStore.store.load())
                }
            }
        }
    }

    @Test fun `LAN WebView observations redact version names that authenticated observations retain`() {
        val vendorPackage = "com.private.vendor.owner"
        val profile = fakeProfile(id = vendorPackage)
        val baseline = VendorIdentity("vendor/panel:11/build", VendorApp(vendorPackage, "device_owner", "1.0", 1L, null))
        val record = VendorSoftwareLedger.encode(VendorSoftwareState(baseline, 10L, emptyList()))
        val numericVersion = "83.0.0.0"
        var version = numericVersion
        val providers = mapOf(
            "provider" to ("com.google.android.webview" to 8300L),
            "process_provider" to ("com.android.webview" to 8200L),
        )
        val (providerPackage, providerCode) = providers.getValue("provider")
        val (boundPackage, boundCode) = providers.getValue("process_provider")

        fun assertWebView(webView: JSONObject, expectedVersion: Any, expectedProfile: String) {
            assertEquals(expectedProfile, webView.getString("profile_id"))
            for ((key, identity) in providers) {
                val (packageName, versionCode) = identity
                val provider = webView.getJSONObject(key)
                assertEquals("$key version_name", expectedVersion, provider.get("version_name"))
                assertEquals("$key package", packageName, provider.getString("package"))
                assertEquals("$key version_code", versionCode, provider.getLong("version_code"))
            }
        }

        PaneldServerHttpFixture(
            statusProfile = profile,
            webViewObservation = {
                WebViewObservation(
                    profile.id, 27, emptySet(), "fixture-process", 1, 0, providerPackage, version, providerCode,
                    emptySet(), null, null, null, "none", boundPackage, version, boundCode,
                )
            },
        ).use { fixture ->
            fixture.configureVendorStatus(profile)
            fixture.config.setSecurityMode(Config.SecurityMode.RELAXED)
            VendorReportStore(fixture, record).use {
                testApplication {
                    application { fixture.mount(this) }
                    suspend fun getJson(path: String): JSONObject {
                        val response = client.get(path)
                        assertEquals(path, HttpStatusCode.OK, response.status)
                        return JSONObject(response.bodyAsText())
                    }

                    for (versionName in listOf(numericVersion, "$numericVersion $vendorPackage", "$numericVersion com.private.vendor.notyetobserved")) {
                        version = versionName
                        val publicVersion = if (versionName == numericVersion) numericVersion else JSONObject.NULL
                        assertWebView(getJson("/api/v1/status").getJSONObject("webview"), publicVersion, "?")
                        assertWebView(getJson("/api/v1/webview"), publicVersion, "?")
                        for (status in authenticatedStatuses(fixture)) {
                            assertWebView(status.getJSONObject("webview"), versionName, profile.id)
                        }
                        assertWebView(authenticatedReply(fixture, "webview.observe"), versionName, profile.id)

                        val rejected = client.post("/api/v1/webview") {
                            contentType(ContentType.Application.Json)
                            setBody("{}")
                        }
                        assertEquals(HttpStatusCode.BadRequest, rejected.status)
                        val publicRejection = JSONObject(rejected.bodyAsText())
                        assertInvalidWebViewRequest(publicRejection)
                        assertWebView(publicRejection, publicVersion, "?")

                        val nativeRejection = checkNotNull(fixture.server.managementRequest(
                            "webview.install", JSONObject(), { error("Relaxed requests do not wait for approval") },
                            HaApiSessionProvider { error("Invalid requests do not fetch blobs") },
                        ))
                        assertEquals("refused", nativeRejection.outcome)
                        assertEquals("invalid_value", nativeRejection.code)
                        val nativeBody = nativeRejection.result as JSONObject
                        assertInvalidWebViewRequest(nativeBody)
                        assertWebView(nativeBody, versionName, profile.id)
                    }
                }
            }
        }
    }

    private fun assertInvalidWebViewRequest(body: JSONObject) {
        assertEquals("invalid_request", body.getString("reason"))
        assertFalse(body.getBoolean("accepted"))
    }

    private suspend fun authenticatedStatuses(fixture: PaneldServerHttpFixture): List<JSONObject> =
        listOf(authenticatedReply(fixture, "status"), JSONObject(fixture.server.managementSnapshot().status))

    private suspend fun authenticatedReply(fixture: PaneldServerHttpFixture, operation: String): JSONObject {
        val reply = checkNotNull(fixture.server.managementRequest(operation, JSONObject(), {}, HaApiSessionProvider {
            error("Observation moves no blobs")
        }))
        assertEquals(operation, "applied", reply.outcome)
        return reply.result as JSONObject
    }
}
