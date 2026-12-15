package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.http.PowerSafetyPresentation
import io.panelassistant.android.platform.AccessibilityActions
import io.panelassistant.android.platform.accessibilityLockScreenSupported
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level coverage for the accessibility lock-screen screen-off route
 * (`GLOBAL_ACTION_LOCK_SCREEN`, API 28+) through [ScreenController], [PowerSafetyPresentation],
 * and the bundled hardware profile defaults.
 */
class AccessibilityLockScreenOffTest {
    private class FakeLockAccessibility(
        private val power: FakeScreenPower,
        var canLock: Boolean = true,
        var lockAccepted: Boolean = true,
        var lockSleeps: Boolean = true,
    ) : AccessibilityActions {
        var lockCalls = 0
        override fun connected() = canLock
        override fun back() = false
        override fun recents() = false
        override fun tap(x: Int, y: Int) = false
        override fun canLockScreen() = canLock
        override fun lockScreen(): Boolean {
            lockCalls++
            if (!canLock || !lockAccepted) return false
            if (lockSleeps) power.interactive = false
            return true
        }
    }

    @Test fun accessibilityLockApiBoundRequiresApi28AndConnectedService() {
        assertFalse(accessibilityLockScreenSupported(27, connected = true))
        assertFalse(accessibilityLockScreenSupported(28, connected = false))
        assertTrue(accessibilityLockScreenSupported(28, connected = true))
        assertTrue(accessibilityLockScreenSupported(30, connected = true))
    }

    @Test fun explicitAccessibilityLockSleepsConfirmsInteractivityAndWakesViaPulseOrPhysicalWake() {
        val backlight = FakeBacklight(level = 140)
        val power = FakeScreenPower()
        val wakeTap = FakeWakeTap()
        val a11y = FakeLockAccessibility(power)
        val sc = ScreenController(
            backlight = backlight,
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertFalse("Android must have left the interactive state", power.interactive)
        assertTrue(sc.looksDark())
        assertEquals(false, sc.observedLit())
        assertFalse("Android-sleep routes never arm the touch overlay", wakeTap.armed)
        assertTrue("sleep never alters brightness", backlight.calls.isEmpty())
        assertEquals(
            RouteSelection(ScreenOff.ACCESSIBILITY_LOCK, ScreenOff.ACCESSIBILITY_LOCK, ScreenController.REASON_DECLARED),
            sc.routeSelection(),
        )

        // Programmatic wake uses the unprivileged wakelock pulse without touching brightness.
        power.interactive = true
        assertTrue(sc.wake())
        assertEquals(1, power.pulses)
        assertFalse(sc.isIntendedOff())
        assertTrue(backlight.calls.isEmpty())

        // External wake (touch / proximity / power button) is adopted through reconcilePhysicalWake().
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertFalse(power.interactive)
        assertFalse(sc.reconcilePhysicalWake())
        power.interactive = true
        assertTrue(sc.reconcilePhysicalWake())
        assertFalse(sc.isIntendedOff())
    }

    @Test fun unconfirmedAccessibilityLockDoesNotCountAsAsleepAndFallsBackToDeviceAdminOrDimFloor() {
        val power = FakeScreenPower()
        val a11y = FakeLockAccessibility(power, canLock = true, lockAccepted = true, lockSleeps = false)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 160),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = a11y,
        )

        // Neither confirmed lock nor device admin: must degrade to the visible dim floor.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertTrue("panel remained interactive", power.interactive)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, sc.routeSelection().selected)
        assertTrue(sc.routeSelection().reason.contains("never-blank floor"))

        // With an active device admin, unconfirmed accessibility lock falls back to lockNow().
        power.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(2, a11y.lockCalls)
        assertEquals(1, power.locks)
        assertFalse(power.interactive)
        assertEquals(ScreenOff.DEVICE_ADMIN, sc.routeSelection().selected)
        assertTrue(sc.routeSelection().reason.contains("device-admin lock"))
    }

    @Test fun unavailableAccessibilityLockSkipsLockCallAndReportsPinOnSecuredFallback() {
        val power = FakeScreenPower(deviceSecure = true)
        val a11y = FakeLockAccessibility(power, canLock = false)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 160),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals("lockScreen must not be called when canLockScreen is false", 0, a11y.lockCalls)

        power.adminActive = false
        a11y.canLock = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertFalse(power.interactive)
        assertTrue(sc.routeSelection().reason, sc.routeSelection().reason.contains("PIN"))
    }

    @Test fun screenTimeoutKeepsExistingDimBoundAndDoesNotUseAccessibilityLockFallback() {
        val power = FakeScreenPower(deviceSecure = true).apply {
            canWrite = true
            stayOnMask = 7
            canWriteSecure = false
            adminActive = false
        }
        val a11y = FakeLockAccessibility(power, canLock = true)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 160),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = ScreenOff.SCREEN_TIMEOUT,
            nap = {},
            accessibility = a11y,
        )

        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals("screen-timeout must keep accessibility lock opt-in until wake is proven", 0, a11y.lockCalls)
        assertTrue("panel must stay awake at visible dim floor rather than entering PIN lock", power.interactive)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, sc.routeSelection().selected)
    }

    @Test fun vendorRpcKeepsAccessibilityLockOptInAndReconcilesAdminFallbackOnUnreadableNode() {
        val vendor = FakeVendorScreen(readable = false, answers = false)
        val power = FakeScreenPower()
        val wakeTap = FakeWakeTap(canArm = false)
        val a11y = FakeLockAccessibility(power, canLock = true)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = wakeTap,
            route = ScreenOff.VENDOR_RPC,
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )

        // Without timeout or device admin, vendor-rpc degrades to visible dim rather than silently taking accessibility lock.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals("vendor-rpc must keep accessibility lock opt-in until wake is proven", 0, a11y.lockCalls)
        assertTrue(power.interactive)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, sc.routeSelection().selected)

        // When vendor-rpc falls back to an active device admin, interactivity is still observed even with unreadable node.
        power.adminActive = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(0, a11y.lockCalls)
        assertEquals(ScreenOff.DEVICE_ADMIN, sc.routeSelection().selected)
        assertFalse(power.interactive)
        assertEquals("fallback Android sleep observes interactivity even when vendor node is unreadable", true, sc.observedDark())
        assertEquals(false, sc.observedLit())

        power.interactive = true
        assertEquals(true, sc.observedLit())
        assertTrue(sc.reconcilePhysicalWake())
        assertFalse(sc.isIntendedOff())
    }

    @Test fun rootedPanelsKeepBlPowerFirstAndNeverUseAccessibilityLock() {
        listOf(ScreenOff.SU_BLPOWER, ScreenOff.DAEMON_BLPOWER).forEach { route ->
            val power = FakeScreenPower()
            val a11y = FakeLockAccessibility(power)
            val root = FakeRootShell(runResult = true)
            val daemon = FakeDaemon(replies = mapOf("SCREEN OFF" to "OK"))
            val sc = ScreenController(
                backlight = FakeBacklight(level = 160),
                power = power,
                root = root,
                daemon = daemon,
                wakeTap = FakeWakeTap(),
                route = route,
                nap = {},
                accessibility = a11y,
            )

            assertEquals(SleepOutcome.APPLIED, sc.sleep())
            assertEquals("rooted $route must never call accessibility lock", 0, a11y.lockCalls)
            assertEquals(ScreenOff.DAEMON_BLPOWER, sc.routeSelection().selected)
        }
    }

    @Test fun powerSafetyPresentationThreadsAccessibilityLockMechanismAndSelectedRoute() {
        val power = FakeScreenPower()
        val a11y = FakeLockAccessibility(power)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 160),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = ScreenOff.ACCESSIBILITY_LOCK,
            nap = {},
            accessibility = a11y,
        )
        sc.sleep()
        val selection = sc.routeSelection()
        val observation = PowerSafetyObservation(
            keepAwakeConfigured = true,
            wakeLockHeld = true,
            wifiLockRequired = false,
            wifiLockHeld = false,
            preventIdleDimConfigured = false,
            screenOffTimeoutMs = 60_000,
            interactive = power.isInteractive(),
            pluggedMask = 1,
            stayOnWhilePluggedIn = 0,
            deviceIdleMode = false,
            ignoringBatteryOptimizations = true,
            screenOffMechanism = selection.declared.name.lowercase(),
            screenOffSelected = selection.selected?.name?.lowercase(),
            screenOffReason = selection.reason,
        )
        val assessment = PowerSafetyPolicy.assess(observation)
        val json = JSONObject(PowerSafetyPresentation.json(PowerSafetyAdvisoryPolicy.evaluate(assessment, PowerRepairCapability.APP_ONLY, null)))
        val diag = PowerSafetyPresentation.diagnosticLine(assessment)
        assertEquals("accessibility_lock", json.getString("screen_off_mechanism"))
        assertEquals("accessibility_lock", json.getString("screen_off_selected"))
        assertTrue(diag, diag.contains("screen_off=accessibility_lock"))
        assertTrue(diag, diag.contains("screen_off_selected=accessibility_lock"))
    }

    @Test fun modernShellyProfilesUseAccessibilityLockAndNeverStartStargateMainActivity() {
        val modernShellyIds = listOf(
            "shelly-wall-display-x2i",
            "shelly-wall-display-v2",
            "shelly-wall-display-xl",
            "shelly-wall-display-x1i",
            "shelly-wall-display-u1",
            "shelly-wall-display-d1",
        )
        modernShellyIds.forEach { id ->
            val profile = BundledProfileFixtures.profile(id)
            assertEquals(id, ScreenOff.ACCESSIBILITY_LOCK, profile.screenOff)
            assertEquals("$id must not declare vendor_service so Stargate MainActivity is never launched", null, profile.vendorService)
        }
        val x2i = BundledProfileFixtures.profile("shelly-wall-display-x2i")
        var vendorStarts = 0
        val starter = VendorServiceStarter(
            service = x2i.vendorService,
            seams = object : VendorServiceStarter.Seams {
                override fun listening(port: Int) = false
                override fun canDrawOverlays() = true
                override fun interactive() = true
                override fun addCover() = true
                override fun removeCover() {}
                override fun startVendor(service: io.panelassistant.android.device.VendorService) { vendorStarts++ }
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
        assertEquals("X2i must never launch Stargate MainActivity", 0, vendorStarts)

        val power = FakeScreenPower()
        val vendor = FakeVendorScreen(readable = true, answers = true)
        val a11y = FakeLockAccessibility(power)
        val sc = ScreenController(
            backlight = FakeBacklight(level = 128),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = x2i.screenOff,
            nap = {},
            vendor = vendor,
            accessibility = a11y,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, a11y.lockCalls)
        assertEquals("X2i screen-off must not call vendor RPC", 0, vendor.calls.size)
        assertEquals(ScreenOff.ACCESSIBILITY_LOCK, sc.routeSelection().selected)

        listOf("meta-portal", "meta-portal-10-gen2").forEach { id ->
            assertEquals(id, ScreenOff.SCREEN_TIMEOUT, BundledProfileFixtures.profile(id).screenOff)
        }
        listOf("nspanel-pro", "s9e", "wf1589t").forEach { id ->
            assertEquals(id, ScreenOff.SU_BLPOWER, BundledProfileFixtures.profile(id).screenOff)
        }
        listOf("tpa10", "smt1019").forEach { id ->
            assertEquals(id, ScreenOff.DAEMON_BLPOWER, BundledProfileFixtures.profile(id).screenOff)
        }
    }
}
