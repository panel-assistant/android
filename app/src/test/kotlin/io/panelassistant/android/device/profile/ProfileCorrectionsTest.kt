package io.panelassistant.android.device.profile

import io.panelassistant.android.control.HandBackHomeController
import io.panelassistant.android.control.HandBackHomePolicy
import io.panelassistant.android.control.TameOwnedMarker
import io.panelassistant.android.control.TameOwnedMarkers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Profile-data verification for the 1.0.10 backport of profile corrections
 * (fields already read by 1.0.x):
 * - Sunworld P76S01 EM3071x light-only and `com.portworld.humansensor` vendor-software default
 * - Tuya TPA10 vendor-app descriptions, defaults, `com.smartos.xinch.provision`, and restore-listed launcher
 * - Sonoff NSPanel Pro Gen 2 relay sysfs and inverted binary proximity polarity
 * - SMT1019 VI530x evdev comment (`ABS_HAT1X` `0x0012`, never `ABS_DISTANCE`)
 */
class ProfileCorrectionsTest {

    @Test fun p76s01DeclaresEm3071xLightOnlyAndListsHumanSensorVendorDefault() {
        val loaded = BundledProfileFixtures.bundledById.getValue("sunworld-p76s01")
        val profile = loaded.profile()

        assertEquals("Ambient light", profile.lightTech)
        assertNull("EM3071x is TYPE_LIGHT-only in V0.02 DTS", profile.proximityTech)

        val humanSensor = loaded.document.provisioning.packages.singleOrNull {
            it.packageName == "com.portworld.humansensor"
        }
        assertNotNull("com.portworld.humansensor must be listed in vendor-software defaults", humanSensor)
        assertEquals(ProfilePackageDesiredState.DISABLED, humanSensor!!.desiredState)
        assertEquals(ProfileProvisioningImportance.RECOMMENDED, humanSensor.importance)
        assertTrue(
            "note must mention persist.sys.humansensor.switch=false",
            humanSensor.note.contains("persist.sys.humansensor.switch=false"),
        )
        assertTrue(profile.tameVendorCandidates.any { it.pkg == "com.portworld.humansensor" && it.defaultTame })
    }

    @Test fun tpa10VendorSoftwareDefaultsKeepLauncherRestoreListed() {
        val loaded = BundledProfileFixtures.bundledById.getValue("tpa10")
        val byPkg = loaded.document.provisioning.packages.associateBy { it.packageName }

        val recommendedPkgs = setOf(
            "com.smartos.xinch.hardware",
            "com.smartos.xinch.provision",
            "com.smartos.xinch.communicate",
            "com.smartos.xinch.smartiot",
            "com.smartos.xinch.smarthome",
            "com.smartos.xinch.monitor",
            "com.tuya.devicetest",
            "com.smartos.xinch.setting",
        )
        for (pkg in recommendedPkgs) {
            val entry = byPkg[pkg]
            assertNotNull("TPA10 must list $pkg", entry)
            assertEquals("$pkg must default to disabled", ProfilePackageDesiredState.DISABLED, entry!!.desiredState)
            assertEquals("$pkg must be recommended", ProfileProvisioningImportance.RECOMMENDED, entry.importance)
        }

        val hardware = byPkg.getValue("com.smartos.xinch.hardware")
        assertFalse("xinch.hardware must not be described as a test app", hardware.note.contains("hardware-test", ignoreCase = true))
        assertTrue("xinch.hardware note must cover radio host", hardware.note.contains("radio", ignoreCase = true))
        assertTrue("xinch.hardware note must cover Alexa", hardware.note.contains("Alexa"))
        assertTrue("xinch.hardware note must cover OTA", hardware.note.contains("OTA"))

        val communicate = byPkg.getValue("com.smartos.xinch.communicate")
        assertTrue("xinch.communicate must be described as intercom/SIP", communicate.note.contains("SIP"))

        val launcher = byPkg.getValue("com.smartos.xinch.launcher")
        assertEquals(ProfilePackageDesiredState.DISABLED, launcher.desiredState)
        assertEquals(ProfileProvisioningImportance.OPTIONAL, launcher.importance)
        assertTrue("launcher must stay restore-listed", "launcher" in launcher.tags)

        val systemUi = byPkg.getValue("com.smartos.xinch.systemui")
        assertEquals(ProfileProvisioningImportance.OPTIONAL, systemUi.importance)
    }

    @Test fun nspanelProGen2DeclaresRelaySysfsAndInvertedBinaryProximityPolarity() {
        val loaded = BundledProfileFixtures.bundledById.getValue("nspanel-pro-gen2")
        val profile = loaded.profile()

        assertEquals("/sys/class/st_relay", profile.relayBase)
        assertEquals(2, profile.relayCount)

        val cal = loaded.document.sensors.proximityCalibration
        assertNotNull("Gen 2 must declare inverted binary proximity polarity", cal)
        assertEquals("binary", cal!!.mode)
        assertEquals(0.0f, cal.clearRaw)
        assertEquals(1.0f, cal.nearRaw)
    }

    @Test fun tpa10HandBackNeverReturnsHomeToProvisionSetupWizard() {
        val tpa10 = BundledProfileFixtures.profile("tpa10")
        val profileKnown = tpa10.tameVendorCandidates.map { it.pkg }.toSet()
        val excludedHomes = tpa10.tameVendorCandidates
            .filter { "setup" in it.tags }
            .mapTo(mutableSetOf()) { it.pkg }
        assertTrue("com.smartos.xinch.provision must be excluded as a setup wizard", "com.smartos.xinch.provision" in excludedHomes)

        var restored = false
        var handedComponent: String? = null
        val controller = HandBackHomeController(
            ownedMarkers = {
                TameOwnedMarkers.Ready(
                    mapOf("com.smartos.xinch.provision" to TameOwnedMarker("com.smartos.xinch.provision", null)),
                )
            },
            packageStates = { pkgs ->
                pkgs.associateWith { pkg ->
                    when (pkg) {
                        "com.smartos.xinch.provision" -> HandBackHomePolicy.PackageState(present = true, disabledByUser = !restored)
                        "com.smartos.xinch.launcher" -> HandBackHomePolicy.PackageState(present = true, disabledByUser = false)
                        else -> HandBackHomePolicy.PackageState(present = false, disabledByUser = null)
                    }
                }
            },
            homeCandidates = {
                listOf(
                    HandBackHomePolicy.HomeCandidate("com.smartos.xinch.provision", "com.smartos.xinch.provision/.OobeActivity", enabled = false),
                    HandBackHomePolicy.HomeCandidate("com.smartos.xinch.launcher", "com.smartos.xinch.launcher/.Launcher", enabled = true),
                )
            },
            clearDesiredState = { true },
            restoreOwned = { restored = true },
            enable = { true },
            setHome = { comp -> handedComponent = comp; true },
            observeHome = { handedComponent ?: "io.panelassistant.android/.DashboardActivity" },
            ownPackage = "io.panelassistant.android",
            previousHomeComponent = { null },
            excludedHomes = excludedHomes,
        )
        val result = controller.handBack(profileKnown)
        assertTrue("hand-back must succeed: $result", result is HandBackHomeController.Result.Done)
        val outcome = (result as HandBackHomeController.Result.Done).outcome
        assertTrue("provision must still be restored", "com.smartos.xinch.provision" in outcome.restored)
        assertEquals("HOME must go to stock launcher, never provision setup wizard", "com.smartos.xinch.launcher", outcome.homeHandedTo)
        assertEquals("com.smartos.xinch.launcher/.Launcher", handedComponent)
    }

    @Test fun smt1019ProfileDocumentsVi530xAbsHat1xNotAbsDistance() {
        val raw = BundledProfileFixtures.bundledById.getValue("smt1019").rawYaml
        assertTrue("smt1019.yaml must document ABS_HAT1X 0x0012", raw.contains("ABS_HAT1X 0x0012"))
        assertFalse("smt1019.yaml must not claim ABS_DISTANCE 0x0012", raw.contains("ABS_DISTANCE 0x0012"))
    }
}
