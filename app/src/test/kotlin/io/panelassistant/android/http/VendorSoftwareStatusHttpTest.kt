package io.panelassistant.android.http

import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareLedger
import io.panelassistant.android.platform.VendorSoftwareMonitor
import io.panelassistant.android.platform.VendorSoftwareStore
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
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
        var record: String? = null
        val monitor = VendorSoftwareMonitor(
            object : VendorSoftwareStore {
                override fun load() = record
                override fun save(encoded: String): Boolean {
                    record = encoded
                    return true
                }
            },
            read = { observed },
            checks = { mapOf("home" to "ok", "profile" to if (observed == previous) "normal-profile" else profile.id) },
            now = { 500L },
            log = {},
        )
        val originalObservation = VendorSoftwareMonitor.latest()
        val latestField = VendorSoftwareMonitor::class.java.getDeclaredField("latest").apply { isAccessible = true }
        try {
            PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
                fixture.useManagementStatus { error("Passive status must not refresh storage") }
                PaneldServer::class.java.getDeclaredField("configLiveValues").apply { isAccessible = true }
                    .set(fixture.server, { emptyMap<String, String>() })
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
                    val savedRecord = checkNotNull(record)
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

                    val reply = checkNotNull(fixture.server.managementRequest("status", JSONObject(), {}, HaApiSessionProvider {
                        error("Status moves no blobs")
                    }))
                    assertEquals("applied", reply.outcome)
                    val snapshot = JSONObject(fixture.server.managementSnapshot().status)
                    for (status in listOf(reply.result as JSONObject, snapshot)) {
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
                    assertEquals(savedRecord, record)
                }
            }
        } finally {
            latestField.set(null, originalObservation)
        }
    }
}
