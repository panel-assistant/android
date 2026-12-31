package io.panelassistant.android.http

import android.app.admin.TestDevicePolicyManager
import android.content.ContentResolver
import android.content.ContextWrapper
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.test.mock.MockPackageManager
import io.panelassistant.android.ServiceVendorSoftware
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.panelassistant.android.testsupport.packagedCatalogues
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
                assertSetupStatus(fixture, adminActive = false, adminRequired = false, vendorRequired = false)
                adminActive = true
                assertSetupStatus(fixture, adminActive = true, adminRequired = false, vendorRequired = false)
                fixture.platformPackages = packages(stargateInstalled = true)
                assertSetupStatus(fixture, adminActive = true, adminRequired = false, vendorRequired = true)
            }
            fixture.platformPackages = packages(stargateInstalled = false)
            for (device in listOf("omni", "aloha", "cipher", "terry")) {
                withDevice(device) {
                    assertSetupStatus(fixture, adminActive = true, adminRequired = false, vendorRequired = true)
                }
            }
        }
    }

    @Test fun `a Portal needs its vendor setup only while one of Meta's values is back or unreadable`() = runBlocking {
        val dreams = "com.facebook.alohaapps.launcher/com.facebook.aloha.app.home.touch.HomeDreamService"
        val keys = listOf("screensaver_components", "screensaver_default_component", "package_verifier_enable")
        PaneldServerHttpFixture().use { fixture ->
            fixture.platformDevicePolicy = TestDevicePolicyManager { true }
            val settings = mutableMapOf<String, String?>()
            var unreadable: String? = null
            fun read(table: String, name: String): String? {
                assertEquals(if (name == "package_verifier_enable") "global" else "secure", table)
                if (name == unreadable) throw SecurityException(name)
                return settings[name]
            }
            fun required() = checkNotNull(
                deviceSetupStatus(fixture.context, { read("secure", it) }, { read("global", it) }) { true },
            ).getBoolean("vendor_setup_required")
            for (device in listOf("omni", "aloha", "cipher", "terry")) withDevice(device) {
                fun inPlace() {
                    unreadable = null
                    keys.zip(listOf("", "", "0")).forEach { (key, value) -> settings[key] = value }
                }
                inPlace()
                assertFalse(device, required())
                for ((key, reset) in keys.zip(listOf(dreams, dreams, "1"))) {
                    for (value in listOf(reset, null)) {
                        inPlace()
                        settings[key] = value
                        assertTrue("$device $key=$value", required())
                    }
                    inPlace()
                    unreadable = key
                    assertTrue("$device $key unreadable", required())
                }
            }
        }
    }

    @Test fun `setup status names the device and tells an unset verifier from an unreadable one`() = runBlocking {
        PaneldServerHttpFixture().use { fixture ->
            fixture.platformDevicePolicy = TestDevicePolicyManager { true }
            fun setup(verifier: () -> String?) = checkNotNull(
                deviceSetupStatus(fixture.context, { "" }, { verifier() }) { true },
            )
            withDevice("omni") {
                assertEquals("omni", setup { "1" }.get("device"))
                assertEquals("1", setup { "1" }.get("package_verifier_enable"))
                assertEquals("0", setup { "0" }.get("package_verifier_enable"))
                assertEquals("unset", setup { null }.get("package_verifier_enable"))
                assertFalse(setup { throw SecurityException() }.has("package_verifier_enable"))
            }
        }
    }

    @Test fun `authenticated status reports admin_required from the active profile screen-off route`() = runBlocking {
        for (route in ScreenOff.entries) {
            val profile = fakeProfile(id = "route-${route.yamlName}", screenOff = route)
            PaneldServerHttpFixture(statusProfile = profile).use { fixture ->
                fixture.configureVendorStatus(profile)
                fixture.platformDevicePolicy = TestDevicePolicyManager { false }
                fixture.platformPackages = packages(stargateInstalled = false)
                withDevice("nspanel") {
                    assertSetupStatus(
                        fixture,
                        adminActive = false,
                        adminRequired = route.usesDeviceAdmin,
                        vendorRequired = false,
                    )
                }
            }
        }
    }

    @Test fun `diagnostics env line and vendor check reflect device admin state and profile need`() {
        val catalogue = packagedCatalogues()
        val english = catalogue.strings(AppLocale.ENGLISH)
        PaneldServerHttpFixture().use { fixture ->
            fixture.platformPackages = packages(stargateInstalled = false)
            val diagContext = object : ContextWrapper(fixture.context) {
                override fun getPackageName(): String = fixture.context.packageName
                override fun getPackageManager(): PackageManager = fixture.context.packageManager
                override fun getSystemService(name: String): Any? = fixture.context.getSystemService(name)
                override fun getFilesDir() = fixture.context.filesDir
                override fun getCacheDir() = fixture.context.cacheDir
                override fun getNoBackupFilesDir() = fixture.context.noBackupFilesDir
                override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
            }
            fun envLine(route: ScreenOff): String = DiagReader.dump(
                diagContext,
                fakeProfile(screenOff = route),
                privilege = PrivilegedRouteObservation(false, false),
                capabilityRows = emptyList(),
                english = english,
            ).lineSequence().single { it.startsWith("[env] ") }

            withDiagBuildFields {
                fixture.platformDevicePolicy = TestDevicePolicyManager { true }
                assertTrue(envLine(ScreenOff.SCREEN_TIMEOUT).contains("device_admin=active/required"))
                assertTrue(envLine(ScreenOff.BRIGHTNESS_ZERO).contains("device_admin=active/not_needed"))

                fixture.platformDevicePolicy = TestDevicePolicyManager { false }
                assertTrue(envLine(ScreenOff.DAEMON_BLPOWER).contains("device_admin=inactive/not_needed"))
                assertTrue(envLine(ScreenOff.VENDOR_RPC).contains("device_admin=inactive/required"))

                fixture.platformDevicePolicy = null
                assertTrue(envLine(ScreenOff.SU_BLPOWER).contains("device_admin=unknown/not_needed"))

                fixture.platformDevicePolicy = TestDevicePolicyManager { throw SecurityException() }
                assertTrue(envLine(ScreenOff.ACCESSIBILITY_LOCK).contains("device_admin=unknown/required"))
            }

            val system = SystemController(FakeSystemEnv(), FakeRootShell(runResult = false))
            fixture.platformDevicePolicy = TestDevicePolicyManager { true }
            assertEquals(
                "ok",
                ServiceVendorSoftware.checks(
                    fixture.context,
                    { fakeProfile(screenOff = ScreenOff.BRIGHTNESS_ZERO) },
                    { system },
                    { fixture.config },
                )["admin"],
            )
            fixture.platformDevicePolicy = TestDevicePolicyManager { false }
            assertEquals(
                "not_needed",
                ServiceVendorSoftware.checks(
                    fixture.context,
                    { fakeProfile(screenOff = ScreenOff.BRIGHTNESS_ZERO) },
                    { system },
                    { fixture.config },
                )["admin"],
            )
            assertEquals(
                "inactive",
                ServiceVendorSoftware.checks(
                    fixture.context,
                    { fakeProfile(screenOff = ScreenOff.SCREEN_TIMEOUT) },
                    { system },
                    { fixture.config },
                )["admin"],
            )
            fixture.platformDevicePolicy = null
            assertEquals(
                "unknown",
                ServiceVendorSoftware.checks(
                    fixture.context,
                    { fakeProfile(screenOff = ScreenOff.BRIGHTNESS_ZERO) },
                    { system },
                    { fixture.config },
                )["admin"],
            )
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
        adminRequired: Boolean,
        vendorRequired: Boolean,
    ) {
        for (status in authenticatedStatuses(fixture)) {
            val setup = status.getJSONObject("device_setup")
            assertEquals(adminActive, setup.get("admin_active"))
            assertEquals(adminRequired, setup.get("admin_required"))
            assertEquals(vendorRequired, setup.get("vendor_setup_required"))
        }
    }

    private fun withDiagBuildFields(block: () -> Unit) {
        val values = mapOf(
            "FINGERPRINT" to "test/panel:11/test",
            "DISPLAY" to "test-display",
            "TYPE" to "user",
            "SUPPORTED_ABIS" to arrayOf("arm64-v8a"),
        )
        val originals = values.map { (name, value) ->
            val field = Build::class.java.getDeclaredField(name)
            val owner = unsafe.staticFieldBase(field)
            val offset = unsafe.staticFieldOffset(field)
            Triple(owner, offset, unsafe.getObject(owner, offset)).also { unsafe.putObject(owner, offset, value) }
        }
        try {
            block()
        } finally {
            originals.forEach { (owner, offset, previous) -> unsafe.putObject(owner, offset, previous) }
        }
    }

    private suspend fun authenticatedStatuses(fixture: PaneldServerHttpFixture): List<JSONObject> {
        val reply = checkNotNull(fixture.server.managementRequest(
            "status", JSONObject(), HaApiSessionProvider { error("Observation moves no blobs") },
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
