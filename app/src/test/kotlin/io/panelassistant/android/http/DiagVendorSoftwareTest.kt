package io.panelassistant.android.http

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
}
