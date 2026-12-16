package io.panelassistant.android.control

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.VendorService
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DataDeviceProfile
import io.panelassistant.android.effectiveScreenOffRoute
import io.panelassistant.android.effectiveVendorServiceForStartup
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.http.handBackHomeDependencies
import io.panelassistant.android.http.handBackHomeRoutes
import io.panelassistant.android.http.vendorBrightnessRestorePort
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE
import io.panelassistant.android.platform.SHELLY_STARGATE_RPC_PORT
import io.panelassistant.android.platform.stargateHasHomeLockdown
import java.net.InetSocketAddress
import java.net.URLDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies Shelly 2.8.6+ Stargate decoupling:
 * - On <= 2.8.5, bundled modern Shelly profiles retain vendor-rpc until live proximity-wake proof exists.
 * - On >= 2.8.6, bundled, pinned, and imported Shelly profiles never launch Stargate MainActivity and
 *   route screen-off to native GLOBAL_ACTION_LOCK_SCREEN (accessibility-lock).
 * - Modern Shelly brightness custody restores cleanly on /api/v1/hand-back-home even when vendor_service is absent.
 */
class ShellyStargateDecouplingTest {

    private val modernShellyIds = listOf(
        "shelly-wall-display-x2i",
        "shelly-wall-display-v2",
        "shelly-wall-display-xl",
        "shelly-wall-display-x1i",
        "shelly-wall-display-u1",
        "shelly-wall-display-d1",
    )

    private class FakeLockAccessibility(private val power: FakeScreenPower) : AccessibilityActions {
        var lockCalls = 0
        override fun connected() = true
        override fun back() = false
        override fun recents() = false
        override fun tap(x: Int, y: Int) = false
        override fun canLockScreen() = true
        override fun lockScreen(): Boolean {
            lockCalls++
            power.interactive = false
            return true
        }
    }

    @Test fun stargateLockdownVersionThresholdMatches286AndFailsClosedOnMissingOrInvalidVersion() {
        listOf("2.5.4-9893aafa", "2.7.4-b7b6bc07", "2.8.5", "2.8.5-b566114e7", "20261108-215335/2.8.5-b566114e7").forEach {
            assertFalse("expected <= 2.8.5 to be unlocked: $it", stargateHasHomeLockdown(it))
        }
        listOf(null, "", "   ", "unknown", "2.8.6", "2.8.6-a461cb29b", "20261208-133308/2.8.6-a461cb29b", "2.8.7-ae4f77ca9", "2.9.0", "3.0.0").forEach {
            assertTrue("expected >= 2.8.6 or unreadable version to fail closed: $it", stargateHasHomeLockdown(it))
        }
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        assertNull("null version read failure must block Stargate launch", effectiveVendorServiceForStartup(x2i.vendorService, null))
        assertNull("malformed version must block Stargate launch", effectiveVendorServiceForStartup(x2i.vendorService, "unparseable"))
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(x2i, null))
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(x2i, "unparseable"))
    }

    @Test fun liveReplacementFrom285To286BlocksScreenOnLaunchAndReevaluatesScreenOffRoute() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var installedVersion: String? = "2.8.5-b566114e7"
        var portListening = false
        var vendorStarts = 0
        var nowMs = 0L

        val starter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = portListening
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: VendorService) {
                    vendorStarts++
                    portListening = true
                }
                override fun bringDashboardBack() {}
                override fun dashboardInFront() = true
                override fun now() = nowMs
                override fun sleep(ms: Long) { nowMs += ms }
                override fun stopping() = false
            },
            executor = { it.run() },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, installedVersion) != null },
        )

        val power = FakeScreenPower()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val resolveRoute = { effectiveScreenOffRoute(x2i, installedVersion) }
        val screen = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = resolveRoute(),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
            resolveRoute = resolveRoute,
        )

        // Phase 1: under 2.8.5, starter launches once and screen-off uses vendor RPC.
        starter.request()
        assertEquals(VendorServiceStarter.State.STARTED, starter.state)
        assertEquals(1, vendorStarts)
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().selected)
        assertEquals(1, vendor.calls.size)
        assertEquals(0, a11y.lockCalls)
        assertTrue(screen.wake())

        // Phase 2: live in-place OTA replaces Stargate 2.8.5 -> 2.8.6 without Android reboot.
        installedVersion = "2.8.6-a461cb29b"
        portListening = false
        nowMs += VendorServiceStarter.RETRY_INTERVAL_MS + 1L

        // Package-replaced callback refreshes policy and route immediately.
        screen.refreshRoute()
        starter.recheckPolicy()
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().declared)
        assertEquals(VendorServiceStarter.State.NONE, starter.state)

        // Next SCREEN_ON requests the existing starter: policy at launch boundary blocks 2.8.6 launch.
        starter.request()
        assertEquals("SCREEN_ON after 2.8.5 -> 2.8.6 replacement must never launch Stargate", 1, vendorStarts)
        assertEquals(VendorServiceStarter.State.NONE, starter.state)

        // Next screen-off uses accessibility-lock with zero additional vendor-RPC calls.
        val rpcCallsBefore = vendor.calls.size
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals(rpcCallsBefore, vendor.calls.size)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().selected)
        power.interactive = true
        assertTrue(screen.wake())

        // Phase 3: version-read failure (null) also fails closed even without a prior refreshRoute() call.
        installedVersion = "2.8.5-b566114e7"
        screen.refreshRoute()
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().declared)
        installedVersion = null
        nowMs += VendorServiceStarter.RETRY_INTERVAL_MS + 1L
        starter.request()
        assertEquals("version-read failure must block launch at boundary", 1, vendorStarts)
        assertEquals(VendorServiceStarter.State.NONE, starter.state)
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(2, a11y.lockCalls)
        assertEquals(rpcCallsBefore, vendor.calls.size)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().selected)
    }

    @Test fun replacementCompletingDuringCoverCreationAbortsLaunchAndRemovesCover() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var installedVersion: String? = "2.8.5-b566114e7"
        var vendorStarts = 0
        var coversAdded = 0
        var coversRemoved = 0
        var nowMs = 0L
        lateinit var starter: VendorServiceStarter
        starter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = false
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover(): Boolean {
                    coversAdded++
                    // Simulate Stargate 2.8.5 -> 2.8.6 completing while the cover is being added.
                    installedVersion = "2.8.6-a461cb29b"
                    starter.recheckPolicy()
                    return true
                }
                override fun removeCover() { coversRemoved++ }
                override fun startVendor(service: VendorService) { vendorStarts++ }
                override fun bringDashboardBack() {}
                override fun dashboardInFront() = true
                override fun now() = nowMs
                override fun sleep(ms: Long) { nowMs += ms }
                override fun stopping() = false
            },
            executor = { it.run() },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, installedVersion) != null },
        )

        starter.request()
        assertEquals(1, coversAdded)
        assertEquals("cover must be removed when launch is aborted", 1, coversRemoved)
        assertEquals("Stargate 2.8.6 must never launch when replacement completes during addCover", 0, vendorStarts)
        assertEquals(VendorServiceStarter.State.NONE, starter.state)
    }

    @Test fun modernShellyProfilesKeepVendorRpcOn285AndSwitchToAccessibilityLockWithoutStargateOn286Plus() {
        modernShellyIds.forEach { id ->
            val profile = BundledProfileFixtures.profile(id)
            // <= 2.8.5 keeps proven vendor-rpc default until live PARTIAL_WAKE_LOCK proximity wake proof runs.
            assertEquals(id, ScreenOff.VENDOR_RPC, effectiveScreenOffRoute(profile, "2.8.5-b566114e7"))
            assertNotNull(id, effectiveVendorServiceForStartup(profile.vendorService, "2.8.5-b566114e7"))

            // >= 2.8.6 suppresses Stargate MainActivity launch and switches screen-off to accessibility-lock.
            assertEquals(id, ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(profile, "2.8.6-a461cb29b"))
            assertNull(id, effectiveVendorServiceForStartup(profile.vendorService, "2.8.6-a461cb29b"))
            assertEquals(id, ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(profile, "2.8.7-ae4f77ca9"))
            assertNull(id, effectiveVendorServiceForStartup(profile.vendorService, "2.8.7-ae4f77ca9"))
        }

        // Caller-level proof on X2i under 2.8.6: 0 Stargate starts, 0 vendor-RPC calls, accessibility lock sleeps.
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var vendorStarts = 0
        val starter = VendorServiceStarter(
            service = effectiveVendorServiceForStartup(x2i.vendorService, "2.8.6-a461cb29b"),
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

        val power = FakeScreenPower()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = effectiveScreenOffRoute(x2i, "2.8.6-a461cb29b"),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals(0, vendor.calls.size)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, sc.routeSelection().selected)
    }

    @Test fun importedProfileRetainingStargateIsProtectedOn286PlusWhileOtherVendorsStayUnaffected() {
        val x2iDoc = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").document
        val imported = DataDeviceProfile(
            x2iDoc.copy(id = "custom.shelly-x2i-imported"),
            "",
            "imported",
            trustedBundledContent = false,
        )
        assertNull(effectiveVendorServiceForStartup(imported.vendorService, "2.8.6-a461cb29b"))
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, effectiveScreenOffRoute(imported, "2.8.6-a461cb29b"))

        val other = VendorService("com.other.vendor", "com.other.vendor.Main", 9000)
        assertEquals(other, effectiveVendorServiceForStartup(other, "2.8.6-a461cb29b"))
    }

    @Test fun onlyModernShellyProfilesWithoutVendorServiceRestoreBrightnessOnRemoval() {
        val migrated = modernShellyIds.map { id ->
            val doc = BundledProfileFixtures.bundledById.getValue(id).document
            DataDeviceProfile(
                doc.copy(
                    platform = doc.platform.copy(launcher = doc.platform.launcher.copy(vendorService = null)),
                    hardware = doc.hardware.copy(screenOff = "accessibility-lock"),
                ),
                "",
                "test",
                trustedBundledContent = true,
            )
        }
        assertNull(vendorBrightnessRestorePort(BundledProfileFixtures.profile("generic")))

        var auto = false
        val calls = mutableListOf<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/rpc/") { exchange ->
                calls += exchange.requestURI.path
                val body = if (exchange.requestURI.path.endsWith("Ui.GetConfig")) {
                    """{"brightness":{"auto":$auto}}"""
                } else {
                    val decoded = URLDecoder.decode(exchange.requestURI.rawQuery, "UTF-8")
                    val value = decoded.contains("true")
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
            val legacy = listOf("shelly-wall-display", "shelly-wall-display-x1", "shelly-wall-display-x2")
            for (profile in migrated + legacy.map { BundledProfileFixtures.profile(it) }) {
                for (original in listOf(null, true, false)) {
                    calls.clear()
                    auto = original != true
                    val storage = fakePreferences()
                    val config = Config(storage.instance).apply { attachProfile(profile) }
                    if (original != null) assertTrue(config.vendorBrightnessCustody().write("active:$original"))
                    val deps = handBackHomeDependencies(
                        config = config,
                        tameController = { error("unused") },
                        profileKnownPackages = { emptySet() },
                        setHome = { true },
                        ownPackage = { "io.panelassistant.android" },
                        restorePort = { vendorBrightnessRestorePort(it)?.let { port ->
                            assertEquals(SHELLY_STARGATE_RPC_PORT, port)
                            server.address.port
                        } },
                    )
                    val context = "${profile.id} original=$original"
                    val restore = original != null && profile.id in modernShellyIds
                    val refused = original != null && !restore
                    testApplication {
                        application {
                            routing {
                                handBackHomeRoutes(deps.copy(handBack = {
                                    HandBackHomeController.Result.Done(HandBackHomePolicy.Outcome(
                                        restored = emptyList(), adopted = emptyList(), outstanding = emptyList(),
                                        homeHandedTo = SHELLY_STARGATE_PACKAGE,
                                    ))
                                }))
                            }
                        }
                        val response = client.post("/api/v1/hand-back-home")
                        val body = org.json.JSONObject(response.bodyAsText())
                        assertEquals(context, if (restore) listOf("/rpc/Ui.SetConfig", "/rpc/Ui.GetConfig") else emptyList(), calls)
                        if (restore) assertEquals(context, original, auto)
                        val expected = when {
                            refused -> "active:$original"
                            restore -> "restored:$original"
                            else -> "restored:untouched"
                        }
                        assertEquals(context, expected, Config(storage.instance).vendorBrightnessCustody().read())
                        assertEquals(context, if (refused) HttpStatusCode.Conflict else HttpStatusCode.OK, response.status)
                        assertEquals(context, !refused, body.getBoolean("ok"))
                        if (refused) assertEquals(context, "vendor-brightness-unrestored", body.getString("error"))
                        else assertEquals(context, if (restore) "restored" else "untouched", body.getString("vendor_brightness"))
                    }
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test fun freshShellyRemovalCompletesUntouchedWithoutTouchingPort8021() {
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
    }
}
