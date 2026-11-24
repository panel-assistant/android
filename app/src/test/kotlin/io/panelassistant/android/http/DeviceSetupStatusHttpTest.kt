package io.panelassistant.android.http

import android.app.admin.TestDevicePolicyManager
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.test.mock.MockPackageManager
import io.panelassistant.android.Config
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import sun.misc.Unsafe

@Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
class DeviceSetupStatusHttpTest {
    @Test fun `authenticated status reads admin and vendor setup applicability afresh`() = runBlocking {
        var adminActive = false
        PaneldServerHttpFixture(statusProfile = fakeProfile()).use { fixture ->
            fixture.configureVendorStatus(fakeProfile())
            fixture.platformDevicePolicy = TestDevicePolicyManager { adminActive }
            fixture.platformPackages = packages(stargateInstalled = false)
            withDevice("nspanel") {
                assertSetupStatus(fixture, adminActive = false, vendorRequired = false)
                adminActive = true
                assertSetupStatus(fixture, adminActive = true, vendorRequired = false)
                fixture.platformPackages = packages(stargateInstalled = true)
                assertSetupStatus(fixture, adminActive = true, vendorRequired = true)
            }
            fixture.platformPackages = packages(stargateInstalled = false)
            for (device in listOf("omni", "aloha")) {
                withDevice(device) {
                    assertSetupStatus(fixture, adminActive = true, vendorRequired = true)
                }
            }
        }
    }

    @Test fun `unavailable platform observations omit setup status from authenticated callers`() = runBlocking {
        PaneldServerHttpFixture(statusProfile = fakeProfile()).use { fixture ->
            fixture.configureVendorStatus(fakeProfile())
            fixture.platformPackages = packages(stargateInstalled = false)
            withDevice("nspanel") {
                for (status in authenticatedStatuses(fixture)) assertFalse(status.has("device_setup"))
                fixture.platformDevicePolicy = TestDevicePolicyManager { throw SecurityException() }
                for (status in authenticatedStatuses(fixture)) assertFalse(status.has("device_setup"))
                fixture.platformDevicePolicy = TestDevicePolicyManager { true }
                fixture.platformPackages = packages(stargateInstalled = null)
                for (status in authenticatedStatuses(fixture)) assertFalse(status.has("device_setup"))
            }
            fixture.platformPackages = packages(stargateInstalled = false)
            withDevice("unknown") {
                for (status in authenticatedStatuses(fixture)) assertFalse(status.has("device_setup"))
            }
        }
    }

    @Test fun `LAN status omits device setup observations`() = runBlocking {
        PaneldServerHttpFixture(statusProfile = fakeProfile()).use { fixture ->
            fixture.configureVendorStatus(fakeProfile())
            fixture.config.setSecurityMode(Config.SecurityMode.RELAXED)
            fixture.platformDevicePolicy = TestDevicePolicyManager { true }
            fixture.platformPackages = packages(stargateInstalled = false)
            withDevice("nspanel") {
                testApplication {
                    application { fixture.mount(this) }
                    val response = client.get("/api/v1/status")
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertFalse(JSONObject(response.bodyAsText()).has("device_setup"))
                }
            }
        }
    }

    private suspend fun assertSetupStatus(
        fixture: PaneldServerHttpFixture,
        adminActive: Boolean,
        vendorRequired: Boolean,
    ) {
        for (status in authenticatedStatuses(fixture)) {
            val setup = status.getJSONObject("device_setup")
            assertEquals(adminActive, setup.get("admin_active"))
            assertEquals(vendorRequired, setup.get("vendor_setup_required"))
        }
    }

    private suspend fun authenticatedStatuses(fixture: PaneldServerHttpFixture): List<JSONObject> {
        val reply = checkNotNull(fixture.server.managementRequest(
            "status", JSONObject(), {}, HaApiSessionProvider { error("Observation moves no blobs") },
        ))
        assertEquals("applied", reply.outcome)
        return listOf(reply.result as JSONObject, JSONObject(fixture.server.managementSnapshot().status))
    }

    private class SetupPackages : MockPackageManager() {
        var stargateInstalled: Boolean? = null

        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
            if (packageName == "cloud.shelly.stargate") {
                val installed = stargateInstalled ?: throw SecurityException()
                if (installed) return PackageInfo().also { it.packageName = packageName }
            }
            throw PackageManager.NameNotFoundException(packageName)
        }
    }

    private fun packages(stargateInstalled: Boolean?) =
        (unsafe.allocateInstance(SetupPackages::class.java) as SetupPackages).apply {
            this.stargateInstalled = stargateInstalled
        }

    private suspend fun withDevice(device: String, block: suspend () -> Unit) {
        val field = Build::class.java.getDeclaredField("DEVICE")
        val owner = unsafe.staticFieldBase(field)
        val offset = unsafe.staticFieldOffset(field)
        val previous = Build.DEVICE
        unsafe.putObject(owner, offset, device)
        try {
            block()
        } finally {
            unsafe.putObject(owner, offset, previous)
        }
    }

    private companion object {
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").run { isAccessible = true; get(null) as Unsafe }
    }
}
