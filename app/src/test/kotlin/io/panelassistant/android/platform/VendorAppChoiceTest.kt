package io.panelassistant.android.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VendorAppChoiceTest {
    private val own = "io.panelassistant.android"
    private val stargate = "cloud.shelly.stargate"

    private fun choose(
        admins: List<String>,
        vendorHome: List<String> = emptyList(),
        owner: String? = null,
        installed: Set<String> = (admins + vendorHome).toSet(),
    ) = VendorSoftwareMonitor.chooseVendorApp(own, admins, vendorHome, { it == owner }, { it in installed })

    @Test fun theX2iDeviceOwnerIsFoundThoughItIsNotAnActiveAdmin() {
        // Read on the X2i 2026-11-18: Stargate owns the device; the only enabled admin is the app's own.
        assertEquals(stargate to "device_owner", choose(admins = listOf(own), vendorHome = listOf(stargate), owner = stargate))
    }

    @Test fun anOwnerFromAnAdminReceiverOutranksTheVendorLauncher() {
        assertEquals("vendor.mdm" to "device_owner",
            choose(admins = listOf("vendor.mdm"), vendorHome = listOf("vendor.home"), owner = "vendor.mdm"))
    }

    @Test fun withoutAnOwnerTheFirstInstalledVendorLauncherIsWatched() {
        assertEquals("b.home" to "vendor_home",
            choose(admins = emptyList(), vendorHome = listOf("a.home", "b.home"), installed = setOf("b.home")))
    }

    @Test fun theAppItselfIsNeverTheVendorApp() {
        assertNull(choose(admins = listOf(own), vendorHome = listOf(own), owner = own))
    }

    @Test fun aPanelWithNeitherWatchesNothing() {
        // A Tuya TPA10: no device owner, and its profile names no vendor launcher.
        assertNull(choose(admins = listOf(own)))
    }
}
