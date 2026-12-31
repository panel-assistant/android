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
import io.panelassistant.android.StartupDashboardLaunch
import io.panelassistant.android.effectiveScreenOffRoute
import io.panelassistant.android.effectiveVendorServiceForStartup
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.homeHandedBack
import io.panelassistant.android.preservePreviousHome
import io.panelassistant.android.shouldOpenDashboardAboveLockedVendorHome
import io.panelassistant.android.startupDashboardLaunchPolicy
import io.panelassistant.android.http.handBackHomeDependencies
import io.panelassistant.android.http.handBackHomeRoutes
import io.panelassistant.android.http.vendorBrightnessRestorePort
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.ActivityRef
import io.panelassistant.android.platform.SHELLY_STARGATE_PACKAGE
import io.panelassistant.android.platform.SHELLY_STARGATE_RPC_PORT
import io.panelassistant.android.platform.stargateConfirmedHomeLockdown
import io.panelassistant.android.platform.stargateHasHomeLockdown
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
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

    @Test fun lockedFirmware287ServiceStartWithShellyHomeWaitsForPort8021RunsOnUpAndOpensDashboardOnce() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        val events = mutableListOf<String>()
        var nowMs = 0L
        var vendorStarts = 0
        var coversAdded = 0
        var dashboardFrontChecks = 0
        var dashboardBroughtBack = 0
        val starter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int): Boolean = nowMs >= 5_000L
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover(): Boolean { coversAdded++; return true }
                override fun removeCover() {}
                override fun startVendor(service: VendorService) { vendorStarts++ }
                override fun bringDashboardBack() {
                    dashboardBroughtBack++
                    events += "bringDashboardBack"
                }
                override fun dashboardInFront(): Boolean {
                    dashboardFrontChecks++
                    events += "dashboardInFront:$dashboardFrontChecks"
                    return dashboardFrontChecks >= 2
                }
                override fun now() = nowMs
                override fun sleep(ms: Long) { nowMs += ms }
                override fun stopping() = false
            },
            executor = { it.run() },
            onUp = { events += "onUp" },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, "2.8.7-ae4f77ca9") != null },
            openDashboardOnLockedHome = { candidate ->
                shouldOpenDashboardAboveLockedVendorHome(
                    service = candidate,
                    stargateVersionName = "2.8.7-ae4f77ca9",
                    defaultHomePackage = SHELLY_STARGATE_PACKAGE,
                    homeHandedBack = false,
                )
            },
        )

        starter.request(atServiceStart = true)
        assertEquals("must never start Stargate MainActivity on locked firmware", 0, vendorStarts)
        assertEquals("must never draw a cover on locked firmware", 0, coversAdded)
        assertEquals(VendorServiceStarter.State.UP, starter.state)
        assertEquals(1, dashboardBroughtBack)
        assertEquals(listOf("onUp", "bringDashboardBack", "dashboardInFront:1", "dashboardInFront:2"), events)
        assertEquals(5_200L, nowMs)

        // Screen-on must never pull the dashboard back over Shelly's app.
        starter.request()
        assertEquals("screen-on must not reopen the dashboard", 1, dashboardBroughtBack)
        assertEquals(VendorServiceStarter.State.UP, starter.state)

        // Even another service-start call on the same starter instance only opens once.
        starter.request(atServiceStart = true)
        assertEquals("must open at most once per service start", 1, dashboardBroughtBack)
        assertEquals(0, vendorStarts)
    }

    @Test fun lockedFirmware287OpensDashboardAnywayWhenPort8021NeverOpensWithin60Seconds() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var nowMs = 0L
        var vendorStarts = 0
        var onUpCalls = 0
        var dashboardBroughtBack = 0
        var frontChecks = 0
        val starter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = false
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: VendorService) { vendorStarts++ }
                override fun bringDashboardBack() { dashboardBroughtBack++ }
                override fun dashboardInFront(): Boolean {
                    frontChecks++
                    return frontChecks >= 1
                }
                override fun now() = nowMs
                override fun sleep(ms: Long) { nowMs += ms }
                override fun stopping() = false
            },
            executor = { it.run() },
            onUp = { onUpCalls++ },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, "2.8.7-ae4f77ca9") != null },
            openDashboardOnLockedHome = { candidate ->
                shouldOpenDashboardAboveLockedVendorHome(
                    service = candidate,
                    stargateVersionName = "2.8.7-ae4f77ca9",
                    defaultHomePackage = SHELLY_STARGATE_PACKAGE,
                    homeHandedBack = false,
                )
            },
        )

        starter.request(atServiceStart = true)
        assertEquals(0, vendorStarts)
        assertEquals("onUp must not run when port 8021 never opened", 0, onUpCalls)
        assertEquals("must wait at most 60 s before opening dashboard anyway", VendorServiceStarter.LATE_LISTEN_MS, nowMs)
        assertEquals("dashboard must still open when port 8021 never opens", 1, dashboardBroughtBack)
        assertEquals(1, frontChecks)
    }

    @Test fun lockedFirmwareCoexistenceGuardsBlockUnreadableVersionOtherHomeLegacyModelsAndRecordedHandBack() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        assertTrue(stargateConfirmedHomeLockdown("2.8.6"))
        assertTrue(stargateConfirmedHomeLockdown("20261208-133308/2.8.6-a461cb29b"))
        assertTrue(stargateConfirmedHomeLockdown("2.8.7-ae4f77ca9"))
        assertFalse(stargateConfirmedHomeLockdown("2.8.5-b566114e7"))
        listOf(null, "", "   ", "unknown").forEach { version ->
            assertFalse("unreadable version $version must not confirm lockdown", stargateConfirmedHomeLockdown(version))
            assertFalse(
                "unreadable version $version must never open dashboard",
                shouldOpenDashboardAboveLockedVendorHome(x2i.vendorService, version, SHELLY_STARGATE_PACKAGE, homeHandedBack = false),
            )
            assertEquals(
                "unreadable version $version with Stargate home must skip startup launch",
                StartupDashboardLaunch.SKIP,
                startupDashboardLaunchPolicy(x2i.vendorService, version, SHELLY_STARGATE_PACKAGE, homeHandedBack = false),
            )
        }

        // Only cloud.shelly.stargate as home defers to locked coexistence.
        listOf("io.panelassistant.android", "com.other.launcher", "android", null).forEach { home ->
            assertFalse(
                "home=$home must not open dashboard via locked path",
                shouldOpenDashboardAboveLockedVendorHome(x2i.vendorService, "2.8.7-ae4f77ca9", home, homeHandedBack = false),
            )
            assertEquals(
                StartupDashboardLaunch.IMMEDIATE,
                startupDashboardLaunchPolicy(x2i.vendorService, "2.8.7-ae4f77ca9", home, homeHandedBack = false),
            )
        }
        assertEquals(
            StartupDashboardLaunch.DEFER_TO_LOCKED_VENDOR_HOME,
            startupDashboardLaunchPolicy(x2i.vendorService, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = false),
        )
        assertEquals(
            StartupDashboardLaunch.IMMEDIATE,
            startupDashboardLaunchPolicy(x2i.vendorService, "2.8.5-b566114e7", SHELLY_STARGATE_PACKAGE, homeHandedBack = false),
        )

        // Legacy original, X1, and X2 profiles have no vendor_service and never trigger.
        listOf("shelly-wall-display", "shelly-wall-display-x1", "shelly-wall-display-x2").forEach { id ->
            val profile = BundledProfileFixtures.profile(id)
            assertNull("$id must have no vendor_service", profile.vendorService)
            assertFalse(
                "$id must never trigger coexistence",
                shouldOpenDashboardAboveLockedVendorHome(profile.vendorService, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = false),
            )
        }

        // Recorded hand-back suppresses coexistence until a fresh explicit takeover clears it.
        val storage = fakePreferences()
        val config = Config(storage.instance)
        assertFalse(config.homeHandedBack)
        assertTrue(config.clearHandBackDesiredState())
        assertTrue("clearHandBackDesiredState must record hand-back", config.homeHandedBack)
        assertEquals(
            StartupDashboardLaunch.SKIP,
            startupDashboardLaunchPolicy(x2i.vendorService, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = config.homeHandedBack),
        )
        assertTrue(config.preservePreviousHome(
            ActivityRef(SHELLY_STARGATE_PACKAGE, "$SHELLY_STARGATE_PACKAGE.activities.SplashActivity"),
            listOf(ActivityRef(SHELLY_STARGATE_PACKAGE, "$SHELLY_STARGATE_PACKAGE.activities.SplashActivity")),
            armTakeover = true,
        ))
        assertFalse("fresh explicit takeover clears recorded hand-back", config.homeHandedBack)

        // Upgraded panel with prior HandBackHomeRoutes brightness restoration treats HOME as handed back.
        for (savedCustody in listOf("restored:true", "restored:false", "restored:untouched", "restoring:unknown", "restoring:true")) {
            val upgraded = Config(fakePreferences(mapOf("device_local_vendor_brightness_custody" to savedCustody)).instance)
            assertTrue("upgrade with custody=$savedCustody must treat HOME as handed back", upgraded.homeHandedBack)
            assertEquals(
                StartupDashboardLaunch.SKIP,
                startupDashboardLaunchPolicy(x2i.vendorService, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = upgraded.homeHandedBack),
            )
            upgraded.setDashboardPackage("io.homeassistant.companion.android")
            assertFalse("changing dashboard clears upgraded hand-back ($savedCustody)", upgraded.homeHandedBack)
        }
        for (liveCustody in listOf("pending", "unknown", "active:true", "active:false")) {
            val live = Config(fakePreferences(mapOf("device_local_vendor_brightness_custody" to liveCustody)).instance)
            assertFalse("live custody=$liveCustody must not be treated as handed back", live.homeHandedBack)
        }

        // Single startup decision: reconcileStartup skips launch on locked 2.8.7 (deferring to starter) and on hand-back.
        var immediateLaunches = 0
        var ensured = 0
        val coordinator = RendererPreparationCoordinator(
            builtinPackage = SystemController.BUILTIN_DASHBOARD,
            state = { RendererPreparationState(SystemController.BUILTIN_DASHBOARD, "http://ha.example:8123", launchPending = true) },
            borrow = { error("already configured") },
            persist = { error("already configured") },
        )
        for (policy in listOf(StartupDashboardLaunch.DEFER_TO_LOCKED_VENDOR_HOME, StartupDashboardLaunch.SKIP)) {
            immediateLaunches = 0
            ensured = 0
            val res = coordinator.reconcileStartup(
                ensureHome = { _, _ -> ensured++ },
                launchHome = { immediateLaunches++ },
                shouldLaunch = { policy == StartupDashboardLaunch.IMMEDIATE },
            )
            assertEquals(RendererPreparationCoordinator.Result.ALREADY_READY, res)
            assertEquals(1, ensured)
            assertEquals("policy=$policy must not launch immediately during reconcileStartup", 0, immediateLaunches)
        }

        // Recheck after onUp: hand-back during onUp blocks bringDashboardBack.
        var handedBackDuringOnUp = false
        var onUpRuns = 0
        var openedAfterHandBack = 0
        val recheckStarter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = true
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: VendorService) { error("must not start Stargate") }
                override fun bringDashboardBack() { openedAfterHandBack++ }
                override fun dashboardInFront() = true
                override fun now() = 0L
                override fun sleep(ms: Long) {}
                override fun stopping() = false
            },
            executor = { it.run() },
            onUp = { onUpRuns++; handedBackDuringOnUp = true },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, "2.8.7-ae4f77ca9") != null },
            openDashboardOnLockedHome = { candidate ->
                shouldOpenDashboardAboveLockedVendorHome(candidate, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = handedBackDuringOnUp)
            },
        )
        recheckStarter.request(atServiceStart = true)
        assertEquals(1, onUpRuns)
        assertEquals("policy flip during onUp must stop dashboard launch", 0, openedAfterHandBack)
        assertEquals(VendorServiceStarter.State.NONE, recheckStarter.state)

        // End-to-end starter guards: unreadable version, hand-back, our-home, screen-on, stopping open nothing.
        for (scenario in listOf("unreadable", "handed-back", "our-home", "screen-on", "stopping")) {
            var dashboardBroughtBack = 0
            var vendorStarts = 0
            var nowMs = 0L
            var stopping = false
            val starter = VendorServiceStarter(
                service = x2i.vendorService,
                seams = object : VendorServiceStarter.Seams {
                    override fun listening(port: Int) = false
                    override fun canDrawOverlays() = true
                    override fun interactive() = true
                    override fun addCover() = true
                    override fun removeCover() {}
                    override fun startVendor(service: VendorService) { vendorStarts++ }
                    override fun bringDashboardBack() { dashboardBroughtBack++ }
                    override fun dashboardInFront() = true
                    override fun now() = nowMs
                    override fun sleep(ms: Long) {
                        nowMs += ms
                        if (scenario == "stopping" && nowMs >= 2_000L) stopping = true
                    }
                    override fun stopping() = stopping
                },
                executor = { it.run() },
                allowLaunch = { candidate ->
                    effectiveVendorServiceForStartup(candidate, if (scenario == "unreadable") null else "2.8.7-ae4f77ca9") != null
                },
                openDashboardOnLockedHome = { candidate ->
                    shouldOpenDashboardAboveLockedVendorHome(
                        service = candidate,
                        stargateVersionName = if (scenario == "unreadable") null else "2.8.7-ae4f77ca9",
                        defaultHomePackage = if (scenario == "our-home") "io.panelassistant.android" else SHELLY_STARGATE_PACKAGE,
                        homeHandedBack = scenario == "handed-back",
                    )
                },
            )
            starter.request(atServiceStart = scenario != "screen-on")
            assertEquals("scenario=$scenario must never start Stargate", 0, vendorStarts)
            assertEquals("scenario=$scenario must never open dashboard", 0, dashboardBroughtBack)
        }

        // An error in onUp must never stop the dashboard from opening on locked firmware.
        var dashboardOpenedAfterOnUpError = 0
        VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = true
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: VendorService) {}
                override fun bringDashboardBack() { dashboardOpenedAfterOnUpError++ }
                override fun dashboardInFront() = true
                override fun now() = 0L
                override fun sleep(ms: Long) {}
                override fun stopping() = false
            },
            executor = { it.run() },
            onUp = { throw IllegalStateException("refused") },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, "2.8.7-ae4f77ca9") != null },
            openDashboardOnLockedHome = { candidate ->
                shouldOpenDashboardAboveLockedVendorHome(candidate, "2.8.7-ae4f77ca9", SHELLY_STARGATE_PACKAGE, homeHandedBack = false)
            },
        ).request(atServiceStart = true)
        assertEquals("dashboard must still open when onUp throws", 1, dashboardOpenedAfterOnUpError)
    }

    @Test fun shellyProfileNotesRecordFirmwareLimitsFor286Lockdown() {
        for (id in listOf("shelly-wall-display-x2i", "shelly-wall-display-v2")) {
            val limitations = BundledProfileFixtures.bundledById.getValue(id).document.metadata.limitations.joinToString("\n")
            assertTrue("$id limitations must document the 2.8.6 firmware limit", "2.8.6" in limitations)
            assertTrue("$id limitations must document 2.8.5 and earlier boundary", "2.8.5" in limitations)
        }
    }
}
