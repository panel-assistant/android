package io.panelassistant.android.http

import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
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
    @Test fun `LAN status redacts packages that authenticated status retains`() {
        val previousPackage = "com.private.vendor.previous"
        val currentPackage = "com.private.vendor.current"
        val previousVersion = "build $previousPackage"
        val currentVersion = "2.1.0"
        val previous = VendorIdentity("vendor/product:11/build1", VendorApp(previousPackage, "vendor_home", previousVersion, 20, null))
        val current = VendorIdentity("vendor/product:11/build2", VendorApp(currentPackage, "device_owner", currentVersion, 21, 100L))
        var observed = previous
        var record: String? = null
        val monitor = VendorSoftwareMonitor(
            object : VendorSoftwareStore {
                override fun load() = record
                override fun save(encoded: String): Boolean {
                    record = encoded
                    return true
                }
            },
            read = { observed }, checks = { mapOf("home" to "ok") }, now = { 500L }, log = {},
        )
        val originalObservation = VendorSoftwareMonitor.latest()
        val latestField = VendorSoftwareMonitor::class.java.getDeclaredField("latest").apply { isAccessible = true }
        try {
            checkNotNull(monitor.observe())
            observed = current
            checkNotNull(monitor.observe())
            PaneldServerHttpFixture().use { fixture ->
                fixture.useManagementStatus { error("Passive status must not refresh storage") }
                PaneldServer::class.java.getDeclaredField("configLiveValues").apply { isAccessible = true }
                    .set(fixture.server, { emptyMap<String, String>() })
                testApplication {
                    application { fixture.mount(this) }
                    val response = client.get("/api/v1/status")
                    assertEquals(HttpStatusCode.OK, response.status)
                    val raw = response.bodyAsText()
                    val hardware = JSONObject(raw).getJSONObject("panel_assistant_hardware")
                    val change = hardware.getJSONObject("vendor_change")
                    val baseline = hardware.getJSONObject("vendor_software")
                    val from = change.getJSONObject("from").getJSONObject("vendor")
                    val to = change.getJSONObject("to").getJSONObject("vendor")
                    assertFalse(raw.contains(previousPackage) || raw.contains(currentPackage))
                    for (app in listOf(baseline, from, to)) assertFalse(app.has("package"))
                    assertEquals("device_owner", baseline.getString("role"))
                    assertEquals(currentVersion, baseline.getString("version_name"))
                    assertEquals(21L, baseline.getLong("version_code"))
                    assertEquals(100L, baseline.getLong("updated_at"))
                    assertEquals("vendor_home", from.getString("role"))
                    assertTrue(from.has("version_name") && from.isNull("version_name"))
                    assertEquals(20L, from.getLong("version_code"))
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
                        val privateHardware = status.getJSONObject("panel_assistant_hardware")
                        val privateChange = privateHardware.getJSONObject("vendor_change")
                        val privateFrom = privateChange.getJSONObject("from").getJSONObject("vendor")
                        val privateTo = privateChange.getJSONObject("to").getJSONObject("vendor")
                        assertEquals(currentPackage, privateHardware.getJSONObject("vendor_software").getString("package"))
                        assertEquals(previousPackage, privateFrom.getString("package"))
                        assertEquals(previousVersion, privateFrom.getString("version_name"))
                        assertEquals(currentPackage, privateTo.getString("package"))
                    }
                }
            }
        } finally {
            latestField.set(null, originalObservation)
        }
    }
}
