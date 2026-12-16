package io.panelassistant.android.control

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.VendorService
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileVendorService
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.effectiveScreenOffRoute
import io.panelassistant.android.effectiveVendorServiceForStartup
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.http.HandBackHomeRouteDependencies
import io.panelassistant.android.http.handBackHomeDependencies
import io.panelassistant.android.http.handBackHomeRoutes
import io.panelassistant.android.http.vendorBrightnessRestorePort
import io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE
import io.panelassistant.android.platform.SHELLY_STARGATE_RPC_PORT
import io.panelassistant.android.testsupport.scratchDirectory
import java.net.InetSocketAddress
import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Shelly 2.8.6+ Stargate decoupling across:
 * 1. Pinned bundled profile migration to accessibility-lock with no vendor_service.
 * 2. Imported profiles that still declare Stargate vendor_service (never started, upgraded to accessibility-lock).
 * 3. Legacy saved vendor brightness custody restore during /api/v1/hand-back-home removal.
 */
class ShellyStargateDecouplingTest {

    private class InMemoryProfilePrefs : ProfilePreferences {
        private val map = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = map[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = map[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            return true
        }
    }

    @Test fun pinnedOldBundledX2iMigratesToAccessibilityLockWithoutStargateVendorService() {
        val dir = scratchDirectory("shelly-pin-migration").toFile()
        try {
            val prefs = InMemoryProfilePrefs()
            val currentBundled = BundledProfileFixtures.rawByName()
            val currentX2iDoc = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").document
            val oldX2iDoc = currentX2iDoc.copy(
                version = "2.8.0",
                requires = currentX2iDoc.requires.copy(
                    drivers = currentX2iDoc.requires.drivers.map { if (it == "screen.accessibility-lock") "screen.vendor-rpc" else it }.toSet(),
                ),
                platform = currentX2iDoc.platform.copy(
                    launcher = currentX2iDoc.platform.launcher.copy(
                        vendorService = ProfileVendorService("$SHELLY_STARGATE_PACKAGE/.activities.MainActivity", SHELLY_STARGATE_RPC_PORT),
                    ),
                ),
                hardware = currentX2iDoc.hardware.copy(screenOff = "vendor-rpc"),
            )
            val oldX2iYaml = ProfileYaml.serialize(oldX2iDoc)
            val oldBundled = currentBundled + ("shelly-wall-display-x2i.yaml" to oldX2iYaml)
            val x2iFacts = DeviceFacts("Jenna", "Jenna", "RD2A.211001.002")

            val oldRegistry = RuntimeProfileRegistry(dir, prefs, { oldBundled }, x2iFacts, BuildConfig.VERSION_NAME, { 1_000L })
            val oldRef = ProfileRef("shelly-wall-display-x2i", ProfileYaml.sha256(oldX2iYaml))
            assertTrue(oldRegistry.select(ProfileSelection.Pinned(oldRef), oldRegistry.status().catalogRevision) is ProfileMutation.Success)
            val oldResolved = oldRegistry.resolveForStartup()
            assertEquals(ScreenOff.VENDOR_RPC, oldResolved.profile.screenOff)
            assertEquals(SHELLY_STARGATE_PACKAGE, oldResolved.profile.vendorService?.packageName)
            assertTrue(oldRegistry.markActivationHealthy(oldResolved.activationGeneration!!))

            // Upgrade to the new bundled catalog: the pinned X2i follows the new bundled revision.
            val upgradedRegistry = RuntimeProfileRegistry(dir, prefs, { currentBundled }, x2iFacts, BuildConfig.VERSION_NAME, { 2_000L })
            val upgradedResolved = upgradedRegistry.resolveForStartup()
            assertEquals("shelly-wall-display-x2i", upgradedResolved.profile.id)
            assertEquals(ScreenOff.ACCESSIBILITY_LOCK, upgradedResolved.profile.screenOff)
            assertNull(upgradedResolved.profile.vendorService)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun importedProfileRetainingStargateVendorServiceNeverStartsStargateAndUsesAccessibilityLock() {
        val x2iDoc = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").document
        val importedDoc = x2iDoc.copy(
            id = "custom.shelly-x2i-old",
            requires = x2iDoc.requires.copy(
                drivers = x2iDoc.requires.drivers.map { if (it == "screen.accessibility-lock") "screen.vendor-rpc" else it }.toSet(),
            ),
            platform = x2iDoc.platform.copy(
                launcher = x2iDoc.platform.launcher.copy(
                    vendorService = ProfileVendorService("$SHELLY_STARGATE_PACKAGE/.activities.MainActivity", SHELLY_STARGATE_RPC_PORT),
                ),
            ),
            hardware = x2iDoc.hardware.copy(screenOff = "vendor-rpc"),
        )
        val importedProfile = io.panelassistant.android.device.profile.DataDeviceProfile(
            importedDoc,
            "",
            "imported",
            trustedBundledContent = false,
        )

        val effectiveService = effectiveVendorServiceForStartup(importedProfile.vendorService)
        assertNull("Stargate vendor_service must be suppressed even on imported profiles", effectiveService)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(importedProfile))

        var vendorStarts = 0
        val starter = VendorServiceStarter(
            service = effectiveService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = false
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: VendorService) { vendorStarts++ }
                override fun bringDashboardBack() {}
                override fun dashboardInFront() = true
                override fun now() = 0L
                override fun sleep(ms: Long) {}
                override fun stopping() = false
            },
            executor = { it.run() },
        )
        starter.request()
        assertEquals(VendorServiceStarter.State.NONE, starter.state)
        assertEquals(0, vendorStarts)

        // Non-Stargate vendor services remain unaffected.
        val other = VendorService("com.other.vendor", "com.other.vendor.Main", 9000)
        assertEquals(other, effectiveVendorServiceForStartup(other))
    }

    @Test fun migratedX2iProfileRestoresSavedVendorBrightnessCustodyOnRemoval() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        assertNull(x2i.vendorService)
        assertEquals(SHELLY_STARGATE_RPC_PORT, vendorBrightnessRestorePort(x2i))
        assertNull(vendorBrightnessRestorePort(BundledProfileFixtures.profile("generic")))

        var auto = false
        val writes = mutableListOf<Boolean>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/rpc/") { exchange ->
                val body = if (exchange.requestURI.path.endsWith("Ui.GetConfig")) {
                    """{"brightness":{"auto":$auto}}"""
                } else {
                    val decoded = URLDecoder.decode(exchange.requestURI.rawQuery, "UTF-8")
                    val value = decoded.contains("true")
                    writes += value
                    auto = value
                    "{}"
                }
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
        try {
            val storage = fakePreferences(mapOf("device_local_vendor_brightness_custody" to "active:true"))
            val config = Config(storage.instance).apply { attachProfile(x2i) }
            val deps = handBackHomeDependencies(
                config = config,
                tameController = { error("unused") },
                profileKnownPackages = { emptySet() },
                setHome = { true },
                ownPackage = { "io.panelassistant.android" },
                restorePort = { profile -> if (vendorBrightnessRestorePort(profile) == SHELLY_STARGATE_RPC_PORT) server.address.port else null },
            )
            var status: HttpStatusCode? = null
            var body = ""
            testApplication {
                application {
                    routing {
                        handBackHomeRoutes(HandBackHomeRouteDependencies(
                            profileKnownPackages = { emptySet() },
                            handBack = {
                                HandBackHomeController.Result.Done(HandBackHomePolicy.Outcome(
                                    restored = emptyList(),
                                    adopted = emptyList(),
                                    outstanding = emptyList(),
                                    homeHandedTo = SHELLY_STARGATE_PACKAGE,
                                ))
                            },
                            recordTamed = { HandBackHomePolicy.RecordOutcome.UNKNOWN },
                            restoreVendorBrightness = deps.restoreVendorBrightness,
                        ))
                    }
                }
                val response = client.post("/api/v1/hand-back-home")
                status = response.status
                body = response.bodyAsText()
            }
            assertEquals(HttpStatusCode.OK, status)
            assertTrue(body, body.contains("\"vendor_brightness\":\"restored\""))
            assertTrue("Stargate auto-brightness must be restored to true", auto)
            assertEquals(listOf(true), writes)
            assertEquals("restored:true", config.vendorBrightnessCustody().read())
        } finally {
            server.stop(0)
        }
    }

    @Test fun freshMigratedX2iRemovalCompletesUntouchedWithoutTouchingPort8021() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        val storage = fakePreferences(mapOf("device_local_vendor_brightness_custody" to "pending"))
        val config = Config(storage.instance).apply { attachProfile(x2i) }
        val deps = handBackHomeDependencies(
            config = config,
            tameController = { error("unused") },
            profileKnownPackages = { emptySet() },
            setHome = { true },
            ownPackage = { "io.panelassistant.android" },
        )
        assertEquals("untouched", deps.restoreVendorBrightness())
        assertEquals("restored:untouched", config.vendorBrightnessCustody().read())
        assertFalse(config.vendorBrightnessCustody().read() == "unrestored")
    }
}
