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
import io.panelassistant.android.http.HandBackHomeRouteDependencies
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
 * - On >= 2.8.6 (or when the version cannot be read), bundled, pinned, and imported Shelly profiles never
 *   launch Stargate MainActivity and route screen-off to native GLOBAL_ACTION_LOCK_SCREEN (accessibility-lock).
 * - Saved vendor brightness custody restores cleanly on /api/v1/hand-back-home even when vendor_service is absent.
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

    @Test fun stargate285BaselineKeepsVendorRpcScreenOffOnAndStargateLaunch() {
        modernShellyIds.forEach { id ->
            val profile = BundledProfileFixtures.profile(id)
            assertEquals(id, ScreenOff.VENDOR_RPC, profile.screenOff)
            val svc = profile.vendorService
            assertNotNull("$id must declare vendor_service for <= 2.8.5", svc)
            assertEquals(id, SHELLY_STARGATE_PACKAGE, svc!!.packageName)
            assertEquals(id, SHELLY_STARGATE_RPC_PORT, svc.port)
        }

        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var portListening = false
        var vendorStarts = 0
        var onUpCalls = 0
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
                override fun now() = 0L
                override fun sleep(ms: Long) {}
                override fun stopping() = false
            },
            executor = { it.run() },
            onUp = { onUpCalls++ },
            allowLaunch = { candidate -> effectiveVendorServiceForStartup(candidate, "2.8.5-b566114e7") != null },
        )
        starter.request()
        assertEquals(VendorServiceStarter.State.STARTED, starter.state)
        assertEquals(1, vendorStarts)
        assertEquals(1, onUpCalls)

        val backlight = FakeBacklight(level = 128)
        val power = FakeScreenPower()
        val wakeTap = FakeWakeTap()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val screen = ScreenController(
            backlight = backlight,
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = effectiveScreenOffRoute(x2i, "2.8.5-b566114e7"),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().selected)
        assertEquals(listOf(false), vendor.calls)
        assertTrue("vendor-rpc sleep arms touch-to-wake overlay", wakeTap.armed)
        assertEquals(0, a11y.lockCalls)
        assertTrue(screen.isIntendedOff())

        assertTrue(screen.wake())
        assertEquals(listOf(false, true), vendor.calls)
        assertFalse("vendor-rpc wake disarms touch-to-wake overlay", wakeTap.armed)
        assertFalse(screen.isIntendedOff())
        assertEquals(0, a11y.lockCalls)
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

    @Test fun liveReplacementDuringActiveVendorRpcOffPreservesDarkObservationAndWakeOverlay() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var installedVersion: String? = "2.8.5-b566114e7"
        val power = FakeScreenPower(interactive = true)
        val wakeTap = FakeWakeTap()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val resolveRoute = { effectiveScreenOffRoute(x2i, installedVersion) }
        val screen = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = resolveRoute(),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
            resolveRoute = resolveRoute,
        )

        // Panel goes dark via vendor-rpc under 2.8.5: Android stays interactive, backlight node is dark, wake overlay is armed.
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().selected)
        assertTrue(power.interactive)
        assertTrue(wakeTap.armed)
        assertEquals(true, screen.observedDark())
        assertEquals(false, screen.observedLit())

        // Stargate 2.8.5 -> 2.8.6 OTA completes while that vendor-rpc off epoch is still active.
        installedVersion = "2.8.6-a461cb29b"
        screen.refreshRoute()
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().declared)

        // Active vendor-rpc off epoch must still be observed via the vendor node, never Android interactivity.
        assertEquals("dark vendor-rpc panel must remain observedDark after live 2.8.6 replacement", true, screen.observedDark())
        assertEquals("dark vendor-rpc panel must not report observedLit from Android interactivity", false, screen.observedLit())
        assertFalse("reconcilePhysicalWake must not falsely adopt Android interactivity as a wake", screen.reconcilePhysicalWake())
        assertTrue("touch-to-wake overlay must stay armed while vendor-rpc off is active", wakeTap.armed)
        assertTrue(screen.isIntendedOff())

        // Waking still uses the applied vendor-rpc route, disarms the overlay, and the NEXT sleep uses accessibility-lock.
        assertTrue(screen.wake())
        assertFalse(wakeTap.armed)
        assertFalse(screen.isIntendedOff())

        val rpcCallsBeforeNextSleep = vendor.calls.size
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().selected)
        assertEquals(1, a11y.lockCalls)
        assertEquals(rpcCallsBeforeNextSleep, vendor.calls.size)
    }

    @Test fun secondExplicitOffAfterOtaPreservesActiveVendorRpcOwnerAndTapWake() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var installedVersion: String? = "2.8.5-b566114e7"
        val power = FakeScreenPower(interactive = true)
        val wakeTap = FakeWakeTap()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val resolveRoute = { effectiveScreenOffRoute(x2i, installedVersion) }
        val screen = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = resolveRoute(),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
            resolveRoute = resolveRoute,
        )

        // Panel goes dark via vendor-rpc under 2.8.5.
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().selected)
        assertTrue(wakeTap.armed)
        assertEquals(false, vendor.lit())

        // Live OTA replaces Stargate 2.8.5 -> 2.8.6 while the vendor-rpc off is still dark.
        installedVersion = "2.8.6-a461cb29b"

        // A second explicit OFF must NOT overwrite the active vendor-rpc owner or invalidate its tap generation.
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals("second OFF must not switch to accessibility-lock while vendor-rpc is still dark", 0, a11y.lockCalls)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().declared)
        assertTrue(wakeTap.armed)
        assertEquals(true, screen.observedDark())
        assertEquals(false, screen.observedLit())

        // Tapping the armed overlay must still match the original generation and relight the vendor node.
        wakeTap.fireTap()
        assertFalse("original tap generation must still wake the panel", screen.isIntendedOff())
        assertFalse(wakeTap.armed)
        assertEquals("vendor backlight node must be relit on wake", true, vendor.lit())

        // Repeat with explicit wake() after a second explicit OFF post-OTA.
        installedVersion = "2.8.5-b566114e7"
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(false, vendor.lit())
        installedVersion = "2.8.6-a461cb29b"
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(0, a11y.lockCalls)
        assertTrue(screen.wake())
        assertEquals("explicit wake must relight the vendor backlight node, not only pulse Android", true, vendor.lit())
        assertFalse(wakeTap.armed)

        // Once unwound, the NEXT sleep switches cleanly to accessibility-lock.
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().selected)
    }

    @Test fun concurrentRefreshRouteDuringSleepUsesSingleSnapshotRoute() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var installedVersion: String? = "2.8.5-b566114e7"
        val power = FakeScreenPower(interactive = true)
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        lateinit var screen: ScreenController
        val wakeTap = object : io.panelassistant.android.platform.WakeTap {
            var armed = false
            override fun canArm() = true
            override fun arm(onTap: () -> Unit): Boolean {
                armed = true
                // Flip to 2.8.6 mid-transition right after refusal/overlay arming, before actuation.
                installedVersion = "2.8.6-a461cb29b"
                screen.refreshRoute()
                return true
            }
            override fun disarm() { armed = false }
        }
        val resolveRoute = { effectiveScreenOffRoute(x2i, installedVersion) }
        screen = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = resolveRoute(),
            nap = {},
            vendor = vendor,
            accessibility = a11y,
            resolveRoute = resolveRoute,
        )

        // Transition resolved VENDOR_RPC at entry and armed wakeTap; mid-transition refreshRoute()
        // must not split actuation onto ACCESSIBILITY_LOCK while leaving wakeTap armed.
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(ScreenOff.VENDOR_RPC, screen.routeSelection().selected)
        assertEquals(0, a11y.lockCalls)
        assertEquals(listOf(false), vendor.calls)
        assertTrue(wakeTap.armed)
    }

    @Test fun refreshRouteDoesNotBlockWhileSleepHoldsMonitor() {
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        val installedVersion = java.util.concurrent.atomic.AtomicReference<String?>("2.8.5-b566114e7")
        val enteredSleep = java.util.concurrent.CountDownLatch(1)
        val releaseSleep = java.util.concurrent.CountDownLatch(1)
        val power = FakeScreenPower(interactive = true).apply {
            canWrite = true
            canWriteSecure = true
            stayOnMask = 0
            shortTimeoutSleeps = false
        }
        val resolveRoute = { effectiveScreenOffRoute(x2i, installedVersion.get()) }
        val screen = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = resolveRoute(),
            nap = {
                enteredSleep.countDown()
                releaseSleep.await(5, java.util.concurrent.TimeUnit.SECONDS)
            },
            vendor = FakeVendorScreen(readable = true, answers = false),
            accessibility = FakeLockAccessibility(power),
            resolveRoute = resolveRoute,
        )

        val sleeper = Thread { screen.sleep() }.apply { isDaemon = true; start() }
        try {
            assertTrue("sleep did not enter nap", enteredSleep.await(5, java.util.concurrent.TimeUnit.SECONDS))
            installedVersion.set("2.8.6-a461cb29b")
            val refreshDone = java.util.concurrent.CountDownLatch(1)
            Thread {
                screen.refreshRoute()
                refreshDone.countDown()
            }.apply { isDaemon = true; start() }
            assertTrue(
                "refreshRoute must not contend with ScreenController's sleep monitor",
                refreshDone.await(1, java.util.concurrent.TimeUnit.SECONDS),
            )
            assertEquals(ScreenOff.ACCESSIBILITY_LOCK, screen.routeSelection().declared)
        } finally {
            releaseSleep.countDown()
            sleeper.join(5_000)
        }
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

    @Test fun shellyProfileWithoutVendorServiceStillRestoresSavedBrightnessCustodyOnRemoval() {
        val x2iDoc = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").document
        val portlessX2i = DataDeviceProfile(
            x2iDoc.copy(
                platform = x2iDoc.platform.copy(launcher = x2iDoc.platform.launcher.copy(vendorService = null)),
                hardware = x2iDoc.hardware.copy(screenOff = "accessibility-lock"),
            ),
            "",
            "test",
            trustedBundledContent = true,
        )
        assertNull(portlessX2i.vendorService)
        assertEquals(SHELLY_STARGATE_RPC_PORT, vendorBrightnessRestorePort(portlessX2i))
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
            val config = Config(storage.instance).apply { attachProfile(portlessX2i) }
            val deps = handBackHomeDependencies(
                config = config,
                tameController = { error("unused") },
                profileKnownPackages = { emptySet() },
                setHome = { true },
                ownPackage = { "io.panelassistant.android" },
                authorize = { _, _, _, _ -> true },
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
            assertTrue(auto)
            assertEquals(listOf(true), writes)
            assertEquals("restored:true", config.vendorBrightnessCustody().read())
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
            authorize = { _, _, _, _ -> true },
        )
        assertEquals("untouched", deps.restoreVendorBrightness())
        assertEquals("restored:untouched", config.vendorBrightnessCustody().read())
    }
}
