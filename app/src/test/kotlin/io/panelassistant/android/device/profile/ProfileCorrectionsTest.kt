package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.control.HandBackHomeController
import io.panelassistant.android.control.HandBackHomePolicy
import io.panelassistant.android.control.TameOwnedMarker
import io.panelassistant.android.control.TameOwnedMarkers
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.device.RelayPolarity
import io.panelassistant.android.sensors.ProximityAcquisitionTier
import io.panelassistant.android.sensors.ProximityCalibrationEngine
import io.panelassistant.android.sensors.ProximityCalibrationRuntime
import io.panelassistant.android.sensors.ProximityModelStore
import io.panelassistant.android.sensors.ProximitySensorHealth
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level matcher and profile-data verification for the profile corrections:
 * - Meta Portal Gen 1 (`aloha` Portal+ 15.6" vs `ohana` Portal 10.1") discriminated by `ro.hardware`
 * - Sunworld P76S01 EM3071x light-only and `com.portworld.humansensor` vendor-software default
 * - Tuya TPA10 vendor-app descriptions, defaults, `com.smartos.xinch.provision`, and restore-listed launcher
 * - Sonoff NSPanel Pro Gen 2 relay sysfs polarity and inverted binary proximity polarity
 * - SMT1019 VI530x evdev comment (`ABS_HAT1X` `0x0012`, never `ABS_DISTANCE`)
 */
class ProfileCorrectionsTest {

    @Test fun portalGen1DiscriminatesAlohaAndOhanaByRoHardwareNeverDeviceAlone() {
        val alohaFacts = DeviceFacts(
            model = "Portal+",
            device = "aloha",
            productVersion = "1.44.4",
            hardware = "aloha",
        )
        val ohanaFacts = DeviceFacts(
            model = "Portal",
            device = "aloha",
            productVersion = "1.44.4",
            hardware = "ohana",
        )
        val deviceOnlyFacts = DeviceFacts(
            model = "Portal",
            device = "aloha",
            productVersion = "1.44.4",
            hardware = "",
        )

        val aloha = resolve(alohaFacts)
        val ohana = resolve(ohanaFacts)
        val deviceOnly = resolve(deviceOnlyFacts)

        assertEquals("meta-portal-plus-gen1", aloha.profile.id)
        assertEquals("meta-portal-10-gen1", ohana.profile.id)
        assertEquals(
            "ro.product.device=aloha without ro.hardware must fall back to meta-portal, never guess aloha/ohana",
            "meta-portal",
            deviceOnly.profile.id,
        )

        val alohaDoc = BundledProfileFixtures.bundledById.getValue("meta-portal-plus-gen1").document
        assertEquals(1920, alohaDoc.display.geometry.single().widthPx)
        assertEquals(1080, alohaDoc.display.geometry.single().heightPx)
        assertEquals(15.6f, alohaDoc.display.geometry.single().activeDiagonalIn)
        assertEquals(false, alohaDoc.sensors.proximityDeclared)
        assertEquals("Ambient light", alohaDoc.sensors.lightTechnology)
        assertEquals("setting", alohaDoc.hardware.backlight?.route)

        val ohanaDoc = BundledProfileFixtures.bundledById.getValue("meta-portal-10-gen1").document
        assertEquals(1280, ohanaDoc.display.geometry.single().widthPx)
        assertEquals(800, ohanaDoc.display.geometry.single().heightPx)
        assertEquals(10.1f, ohanaDoc.display.geometry.single().activeDiagonalIn)
        assertEquals(false, ohanaDoc.sensors.proximityDeclared)
        assertEquals("Ambient light", ohanaDoc.sensors.lightTechnology)
    }

    @Test fun p76s01DeclaresEm3071xLightOnlyAndListsHumanSensorVendorDefault() {
        val loaded = BundledProfileFixtures.bundledById.getValue("sunworld-p76s01")
        val profile = loaded.profile()

        assertEquals("Ambient light", profile.lightTech)
        assertNull("EM3071x is TYPE_LIGHT-only in V0.02 DTS", profile.proximityTech)
        assertTrue("/sys/ex_ctl/human remains enabled for optional motion input", profile.hasExCtlHuman)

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
        assertEquals(RelayPolarity.NORMAL, profile.relayPolarity)
        assertEquals(160, profile.displayGeometry(480, 480)?.factoryBaseDpi)
        assertTrue(loaded.document.metadata.testedFirmware.isNotEmpty())

        val cal = loaded.document.sensors.proximityCalibration
        assertNotNull("Gen 2 must declare inverted binary proximity polarity", cal)
        assertEquals("binary", cal!!.mode)
        assertEquals(0.0f, cal.clearRaw)
        assertEquals(1.0f, cal.nearRaw)

        // Prove STK -> ANDROID_BINARY demotion preserves Gen 2's inverted 0=clear / 1=near polarity.
        var clockMs = 1_000L
        val runtime = ProximityCalibrationRuntime(
            sourceIdentity = "st_psensor",
            profileId = profile.id,
            profileBaseline = null,
            store = EmptyProximityModelStore(),
            elapsed = { clockMs },
            wall = { clockMs },
            observedSourceMode = ProximityCalibrationEngine.Mode.RANGED,
            acquisitionTier = ProximityAcquisitionTier.SYSFS_ST_PSENSOR,
            halProfileBaseline = ProximityCalibrationRuntime.fromProfile(cal),
        )
        runtime.setAcquisitionTier(ProximityAcquisitionTier.ANDROID_BINARY, ProximitySensorHealth.DEGRADED, "android-hal")
        clockMs += 200L
        runtime.observe(0.0f, clockMs, sparseReporting = false)
        clockMs += 200L
        val clearDecision = runtime.observe(0.0f, clockMs, sparseReporting = false)
        assertEquals("0.0 must classify as clear after STK->HAL demotion", false, clearDecision.near)
        clockMs += 200L
        runtime.observe(1.0f, clockMs, sparseReporting = false)
        clockMs += 200L
        val nearDecision = runtime.observe(1.0f, clockMs, sparseReporting = false)
        assertEquals("1.0 must classify as near after STK->HAL demotion", true, nearDecision.near)
        runtime.close()
    }

    @Test fun tpa10HandBackNeverReturnsHomeToProvisionSetupWizard() {
        val tpa10 = BundledProfileFixtures.profile("tpa10")
        val profileKnown = tpa10.tameVendorCandidates.map { it.pkg }.toSet()
        val excludedHomes = tpa10.tameVendorCandidates
            .filter { "setup" in it.tags }
            .mapTo(mutableSetOf()) { it.pkg }
        assertTrue("com.smartos.xinch.provision must be excluded as a setup wizard", "com.smartos.xinch.provision" in excludedHomes)

        // Provision was disabled by ha-paneld (owned marker) and declares CATEGORY_HOME, while the stock
        // launcher is already enabled and previousHomeComponent is unknown. Hand-back must still restore
        // provision, but MUST hand HOME to com.smartos.xinch.launcher rather than the setup wizard.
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
        val loaded = BundledProfileFixtures.bundledById.getValue("smt1019")
        val raw = loaded.rawYaml
        assertTrue("smt1019.yaml must document ABS_HAT1X 0x0012", raw.contains("ABS_HAT1X 0x0012"))
        assertFalse("smt1019.yaml must not claim ABS_DISTANCE 0x0012", raw.contains("ABS_DISTANCE 0x0012"))
        val geometry = requireNotNull(loaded.profile().displayGeometry(800, 1280))
        assertEquals(160, geometry.factoryBaseDpi)
        assertEquals(10.1, requireNotNull(geometry.physical).diagonalInches, 0.01)
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val dir = scratchDirectory("profile-corrections").toFile().also { it.deleteOnExit() }
        val registry = RuntimeProfileRegistry(
            filesDir = File(dir, "profiles"),
            preferences = InMemoryPreferences(),
            bundledLoader = { BundledProfileFixtures.rawByName() },
            facts = facts,
            coreVersion = BuildConfig.VERSION_NAME,
            clock = { 1_700_000_000_000L },
        )
        return registry.resolveForStartup()
    }

    private class EmptyProximityModelStore : ProximityModelStore {
        override fun readProximityModel(fingerprint: String): EntityCatalogStore.ProximityModelRow? = null
        override fun writeProximityBatch(
            model: EntityCatalogStore.ProximityModelRow,
            rollups: List<EntityCatalogStore.ProximityRollupRow>,
            episodes: List<EntityCatalogStore.ProximityEpisodeRow>,
            now: Long,
        ) = Unit
        override fun clearProximityLearning(fingerprint: String) = Unit
        override fun replaceProximityModel(
            model: EntityCatalogStore.ProximityModelRow,
            replacing: List<String>,
            now: Long,
        ) = Unit
        override fun insertProximityModelIfAbsent(model: EntityCatalogStore.ProximityModelRow): Boolean = false
        override fun close() = Unit
    }

    private class InMemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) ->
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
            return true
        }
    }
}
