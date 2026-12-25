package io.panelassistant.android.http

import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.control.fakeProfile
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.platform.VendorApp
import io.panelassistant.android.platform.VendorIdentity
import io.panelassistant.android.platform.VendorSoftwareState
import io.panelassistant.android.platform.VendorTransition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The diagnostics download is pasted into public issues: the vendor lines keep a custom profile's package private. */
class DiagVendorSoftwareTest {
    @Test fun vendorLinesCarryRoleAndVersionButNoPackageName() {
        val old = VendorIdentity("acme/panel:11/1.0", VendorApp("com.private.organization.launcher", "vendor_home", "3.1", 31, null))
        val new = old.copy(app = old.app!!.copy(versionName = "3.2", versionCode = 32))
        val lines = DiagReader.vendorSoftwareLines(
            VendorSoftwareState(new, 0, listOf(VendorTransition(0, old, new, mapOf("home" to "ok")))),
        )
        assertEquals(2, lines.size)
        assertTrue(lines.toString(), lines.none { "com.private" in it || "organization" in it })
        assertTrue(lines[0], lines[0].contains("vendor=vendor_home 3.2 (32)"))
        assertTrue(lines[1], lines[1].contains("vendor_home 3.1 (31) -> vendor_home 3.2 (32)") && lines[1].contains("home=ok"))
    }

    @Test fun publicVendorVersionsRejectPackageNamesAndMultilineValues() {
        val previousPackage = "com.private.previous"
        val packageName = "com.private.launcher"
        val old = VendorIdentity("acme/panel:11/1.0", VendorApp(previousPackage, "vendor_home", "3.1 $previousPackage", 31, null))
        val new = old.copy(app = VendorApp(packageName, "vendor_home", "3.2\nprivate detail", 32, null))
        val lines = DiagReader.vendorSoftwareLines(
            VendorSoftwareState(new, 0, listOf(VendorTransition(0, old, new, mapOf("home" to "ok")))),
        )
        val dump = lines.joinToString("\n")
        assertFalse(dump.contains(previousPackage) || dump.contains(packageName) || dump.contains("private detail"))
        assertTrue(lines[1], lines[1].contains("vendor_home ? (31) -> vendor_home ? (32)"))
        assertEquals("[vendor-app] version=?", DiagReader.vendorAppLine("3.2 $packageName", listOf(packageName)))
        assertEquals("[vendor-app] version=?", DiagReader.vendorAppLine("3.2\n3.3", listOf(packageName)))
    }

    @Test fun vendorReportKeepsWatchedPackageNamesOutOfVersionsAndChecks() {
        val retiredPackage = "com.private.retired"
        val previousPackage = "com.private.previous"
        val currentPackage = "com.private.launcher"
        val retired = VendorIdentity("acme/panel:11/$previousPackage", VendorApp(retiredPackage, "vendor_home", "3.0", 30, null))
        val previous = VendorIdentity("acme/panel:11/1.0", VendorApp(previousPackage, "vendor_home", "3.1 $retiredPackage", 31, null))
        val current = previous.copy(app = VendorApp(currentPackage, "device_owner", "3.2 $previousPackage", 32, null))
        val state = VendorSoftwareState(current, 2000, listOf(
            VendorTransition(1000, retired, previous, mapOf("profile" to "normal-profile")),
            VendorTransition(2000, previous, current, mapOf("home" to "ok", "profile" to currentPackage)),
        ))

        val lines = DiagReader.vendorSoftwareLines(state)
        val dump = lines.joinToString("\n")
        for (packageName in listOf(retiredPackage, previousPackage, currentPackage)) {
            assertFalse("Vendor diagnostics disclosed $packageName: $dump", dump.contains(packageName))
        }
        assertTrue(lines[0], lines[0].contains("device_owner ? (32)") && lines[0].contains(current.fingerprint))
        assertTrue(lines[1], lines[1].contains("vendor_home 3.0 (30)") && lines[1].contains("profile=normal-profile"))
        assertTrue(lines[2], lines[2].contains("vendor_home ? (31) -> device_owner ? (32)") && lines[2].contains("home=ok"))
    }

    @Test fun matchLineNamesTheFieldsAProfileMatchesOnAndKeepsWatchedPackagesPrivate() {
        val line = DiagReader.matchFactsLine(
            DeviceFacts(
                model = "Echo Show 5", device = "cronos", productVersion = "com.private.launcher",
                buildDisplay = "PF130I.O1.V10.32.RC-V01.8788",
                lineageDevice = "cronos_lineage", systemDevice = "rk3566-userdebug 11 eng.root.2023",
                oemProductBrand = "Acme", oemProductName = "P10 com.unlisted.owner",
            ),
            PublicVendorMetadata(listOf("com.private.launcher")),
        )
        assertEquals(
            "[match] model=Echo Show 5 | device=cronos | product_version=? | build_display=PF130I.O1.V10.32.RC-V01.8788 | lineage_device=cronos_lineage | " +
                "system_device=rk3566-userdebug 11 eng.root.2023 | oem_product_brand=Acme | oem_product_name=?",
            line,
        )
    }

    @Test fun profileLineKeepsAProfileIdThatMatchesItsWatchedPackagePrivate() {
        val packageName = "com.private.launcher"
        val profile = object : DeviceProfile by fakeProfile(id = packageName) {
            override val vendorHomePackages = setOf(packageName)
        }
        val line = DiagReader.profileLine(profile)
        assertFalse(line, line.contains(packageName))
        assertTrue(line, line.contains("revision=${profile.revision.take(12)}"))
    }
}
