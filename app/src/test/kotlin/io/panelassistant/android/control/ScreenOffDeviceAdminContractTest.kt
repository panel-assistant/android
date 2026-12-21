package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.platform.AccessibilityActions
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Verifies [ScreenOff.usesDeviceAdmin] against the real [ScreenController.sleep] fallback chain:
 * a route declares device admin needed if and only if [ScreenController.sleep] can reach
 * `DevicePolicyManager.lockNow()` when its primary mechanism is unavailable.
 */
class ScreenOffDeviceAdminContractTest {
    private object UnavailableAccessibility : AccessibilityActions {
        override fun connected() = false
        override fun back() = false
        override fun recents() = false
        override fun tap(x: Int, y: Int) = false
        override fun canLockScreen() = false
        override fun lockScreen() = false
    }

    private fun sleepReachesLockNow(route: ScreenOff): Boolean {
        val power = FakeScreenPower().apply {
            adminActive = true
            canWrite = false
            stayOnMask = 1
            lockSleeps = true
        }
        val controller = ScreenController(
            backlight = FakeBacklight(level = 160),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = FakeDaemon(available = false),
            wakeTap = FakeWakeTap(),
            route = route,
            nap = {},
            vendor = FakeVendorScreen(answers = false, node = 160),
            accessibility = UnavailableAccessibility,
        )
        controller.sleep()
        return power.locks > 0
    }

    @Test fun everyScreenOffRouteDeclaresUsesDeviceAdminIffSleepCanInvokeLockNow() {
        for (route in ScreenOff.entries) {
            assertEquals(
                "ScreenOff.${route.name}.usesDeviceAdmin disagreed with ScreenController.sleep() lockNow() reachability",
                sleepReachesLockNow(route),
                route.usesDeviceAdmin,
            )
        }
    }

    @Test fun everyBundledProfileMatchesScreenControllerLockNowReachability() {
        val profiles = BundledProfileFixtures.bundled.map { it.profile() }
        for (profile in profiles) {
            assertEquals(
                "Bundled profile ${profile.id} (${profile.screenOff}) disagreed with ScreenController.sleep()",
                sleepReachesLockNow(profile.screenOff),
                profile.screenOff.usesDeviceAdmin,
            )
        }

        val adminProfiles = profiles.filter { it.screenOff.usesDeviceAdmin }.map { it.id }.toSet()
        assertEquals(
            setOf(
                "amazon-fire-hd-10-trona",
                "meta-portal",
                "meta-portal-10-gen1",
                "meta-portal-10-gen2",
                "meta-portal-go",
                "meta-portal-plus-gen1",
                "shelly-wall-display-d1",
                "shelly-wall-display-u1",
                "shelly-wall-display-v2",
                "shelly-wall-display-x1i",
                "shelly-wall-display-x2i",
                "shelly-wall-display-xl",
            ),
            adminProfiles,
        )
    }
}
