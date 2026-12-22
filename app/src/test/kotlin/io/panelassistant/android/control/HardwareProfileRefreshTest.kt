package io.panelassistant.android.control

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileRef
import io.panelassistant.android.device.profile.ProfileRisk
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.ResolvedProfile
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.device.profile.matchedRule
import io.panelassistant.android.hardware.GpioControl
import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.input.EvdevStreamSession
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.sensors.ProximityAcquisition
import io.panelassistant.android.sensors.proximityAcquisition
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level contracts for the S9E, TPA10, SMT1019, ZX-SMT156 and ZX-SMT97 hardware profile
 * refresh: profile matching, per-board `/dev/gpio_control` relay indices, TPA10 VI5300/evdev
 * switch routing, and safety bounds against colliding or imported hardware profiles.
 */
class HardwareProfileRefreshTest {

    @Test fun smt1019DrivesRelaysAtIndices3And2AndPreservesVi530xAndClimate() {
        val resolved = resolve(SMT1019)
        assertEquals("smt1019", resolved.profile.id)
        assertTrue(resolved.profile.hasVi530x)
        assertTrue(resolved.profile.hasCht8305)
        assertEquals(listOf(3, 2), resolved.profile.relayGpioControl)
        assertEquals(2, resolved.profile.relayCount)

        val gpio = FakeGpio()
        val relay = RelayController(
            resolved.profile,
            FakeRootShell(),
            gpioControl = gpio,
            buildDisplay = { SMT1019.buildDisplay },
            buildDevice = { SMT1019.device },
        )
        assertEquals(2, relay.count())
        assertTrue(relay.set(1, true))
        assertTrue(relay.set(2, false))
        assertFalse(relay.set(3, true))
        assertEquals(listOf(3 to true, 2 to false), gpio.writes)
        gpio.state[3] = true
        gpio.state[2] = false
        assertEquals(true, relay.read(1))
        assertEquals(false, relay.read(2))
        // Digital IO-1/IO-2 (indices 0 and 1) stay distinct from mains relays and are never driven.
        assertEquals(listOf(0, 1), GpioControlRelays.SMT_DIGITAL_IO_GPIOS)
        assertTrue(gpio.writes.none { it.first in GpioControlRelays.SMT_DIGITAL_IO_GPIOS })
    }

    @Test fun smt1019DeclaresAlsOnlyStk3x1xVi530xProximityAndRecommendedVendorTameSet() {
        val shipped = BundledProfileFixtures.bundledById.getValue("smt1019")
        val resolved = resolve(SMT1019)
        val profile = resolved.profile

        // ls_stk3x1x@48 is TYPE_LIGHT-only (no ps_stk3x1x proximity); proximity comes exclusively from vi530x@6c.
        assertEquals("Ambient light", profile.lightTech)
        assertNull(profile.proximityTech)
        assertTrue(profile.hasVi530x)
        assertTrue(profile.hasCht8305)
        assertTrue("sensor.android" in shipped.document.requires.drivers)
        assertTrue("sensor.vi530x-daemon" in shipped.document.requires.drivers)
        assertTrue("sensor.cht8305-daemon" in shipped.document.requires.drivers)
        // No ps_stk3x1x/ps_stk3a5x node is bound, so the sysfs STK probe is false. With no I2C STK bus either,
        // the ToF is selected; a present I2C STK bus would rank first and demote to VI530x on error.
        assertEquals(
            ProximityAcquisition.VI530X,
            proximityAcquisition(
                hasVi530x = profile.hasVi530x,
                proximityGpio = profile.proximityGpio,
                hasHal = true,
                hasStkRaw = false,
                hasKeyProximity = profile.proximityKeys != null,
                proximityDeclared = profile.proximityDeclared,
                hasStkI2c = false,
            ),
        )

        // Recommended Tame Vendor Software entries are tamed by default; optional entries stay opt-in.
        val recommended = profile.tameVendorCandidates.filter { it.defaultTame }.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.elc.smt_test",
                "com.elclcd.otaupdater",
                "com.DeviceTest",
                "com.rockchip.devicetest",
                "com.iiyama.webview.demo",
                "com.elclcd.multifunctionclock",
            ),
            recommended,
        )
        val optional = profile.tameVendorCandidates.filterNot { it.defaultTame }.map { it.pkg }.toSet()
        assertEquals(
            setOf(
                "com.elclcd.commonkeepalive",
                "com.android.rockchip.camera2",
            ),
            optional,
        )
        assertTrue(
            ProfileRisk.PACKAGE_DISABLE_RECOMMENDATIONS in ProfileValidator.risks(shipped.document, overridesBundled = false),
        )
    }

    @Test fun smt156DrivesRelaysAtIndices3And2AcrossSmt156FirmwareAndDocumentsSingleOwnerOrder() {
        val shipped = BundledProfileFixtures.bundledById.getValue("zx-smt156")
        assertTrue(
            shipped.document.metadata.limitations.any {
                "one owner report" in it && "swapped only on a new report" in it
            },
        )

        for (display in listOf(
            SMT156_EXACT.buildDisplay,
            "ZX-SMT156-R128V1.2B-15.6-GG-J4.79U-20250926",
            "ZX-SMT156-R128V1.2A",
            "zx-smt156-r128v1.2b",
        )) {
            val facts = SMT156_EXACT.copy(buildDisplay = display)
            val resolved = resolve(facts)
            assertEquals(display, "zx-smt156", resolved.profile.id)
            assertEquals(display, listOf(3, 2), resolved.profile.relayGpioControl)
            assertEquals(display, 2, resolved.profile.relayCount)

            val gpio = FakeGpio()
            val relay = RelayController(
                resolved.profile,
                FakeRootShell(),
                gpioControl = gpio,
                buildDisplay = { display },
                buildDevice = { facts.device },
            )
            assertEquals(display, 2, relay.count())
            assertTrue(display, relay.set(1, true))
            assertTrue(display, relay.set(2, true))
            assertFalse(display, relay.set(3, true))
            assertEquals(display, listOf(3 to true, 2 to true), gpio.writes)
            gpio.state[3] = true
            gpio.state[2] = false
            assertEquals(display, true, relay.read(1))
            assertEquals(display, false, relay.read(2))
            // Digital IO-1/IO-2 (indices 0 and 1) stay distinct from mains relays: the relays never drive them.
            assertEquals(listOf(0, 1), GpioControlRelays.SMT_DIGITAL_IO_GPIOS)
            assertTrue(display, gpio.writes.none { it.first in GpioControlRelays.SMT_DIGITAL_IO_GPIOS })
        }
    }

    @Test fun nonSmt156OrNearMissFirmwareFailsClosedWithoutTouchingGpio() {
        val forbidden = object : GpioControl {
            override fun available(): Boolean = error("unexpected GPIO probe")
            override fun read(gpio: Int): Boolean? = error("unexpected GPIO read")
            override fun write(gpio: Int, on: Boolean): Boolean = error("unexpected GPIO write")
        }
        val profile = resolve(SMT156_EXACT).profile
        for ((device, display) in listOf(
            "rk3566_t" to "ZX-SMT97-R128V1.2A-GG-9.7-J4.62-20250106",
            "rk3566_t" to "ZX-SMT1560-R128V1.0",
            "rk3566_t" to "ZX-SMT156",
            "rk3566_t" to "",
            "wf1589t" to SMT156_EXACT.buildDisplay,
            "WF2489T" to SMT1019.buildDisplay,
        )) {
            val relay = RelayController(profile, FakeRootShell(), gpioControl = forbidden,
                buildDisplay = { display }, buildDevice = { device })
            assertEquals("$device/$display", 0, relay.count())
            for (channel in 1..2) {
                assertNull("$device/$display", relay.read(channel))
                assertFalse("$device/$display", relay.set(channel, true))
            }
        }
    }

    @Test fun smt1019RelaysFailClosedOnWrongBoardAndPinIsRefusedElsewhere() {
        val smt1019Profile = resolve(SMT1019).profile
        // Unreviewed wf2489-containing names, generic RK3576, and cross-profile SMT156 boards all fail closed.
        for ((device, display) in listOf(
            "wf1589t" to "UQ1A.240205.004.B1",
            "other-wf2489-board" to "Unreviewed",
            "wf2489" to "UQ1A.240205.004.B1",
            "wf2489t-other" to "Unreviewed",
            "generic-rk3576" to "Unreviewed",
            "rk3566_t" to SMT156_EXACT.buildDisplay,
        )) {
            val wrongBoardGpio = FakeGpio()
            val wrongBoard = RelayController(
                smt1019Profile,
                FakeRootShell(),
                gpioControl = wrongBoardGpio,
                buildDisplay = { display },
                buildDevice = { device },
            )
            assertEquals("$device/$display", 0, wrongBoard.count())
            assertFalse("$device/$display", wrongBoard.set(1, true))
            assertTrue("$device/$display", wrongBoardGpio.writes.isEmpty())
        }

        for ((facts, accepted) in listOf(
            DeviceFacts("rk3576_u", "wf1589t", "") to false,
            SMT1019 to true,
        )) withRegistry(facts) { registry ->
            val ref = BundledProfileFixtures.bundledById.getValue("smt1019").let { ProfileRef(it.document.id, it.rawSha256) }
            val selected = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)
            assertEquals("$facts $selected", accepted, selected is ProfileMutation.Success)
        }
    }

    @Test fun validatorKeepsPerProfileGpioControlBoundsAndRefusesImportsAndSwaps() {
        for (id in listOf("smt1019", "zx-smt156", "zx-smt97")) {
            val shipped = BundledProfileFixtures.bundledById.getValue(id)
            assertTrue(
                "$id shipped profile must validate cleanly",
                ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = true)
                    .none { it.path == "hardware.relay_gpio_control" },
            )
            // Imported copies of even a reviewed mapping stay rejected.
            val importedIssues = ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = false)
            assertTrue("$id imported copy must be refused", importedIssues.any { it.path == "hardware.relay_gpio_control" })
        }

        // Swapping mappings across profiles (e.g. SMT97 [4,5] onto SMT1019, or SMT [3,2] onto SMT97) is refused.
        val smt1019Swapped = BundledProfileFixtures.bundledById.getValue("smt1019").rawYaml
            .replace("  relay_gpio_control:\n    - 3\n    - 2", "  relay_gpio_control:\n    - 4\n    - 5")
        val smt1019Doc = requireNotNull(ProfileYaml.parse(smt1019Swapped).document)
        assertTrue(
            ProfileValidator.validate(smt1019Doc, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "hardware.relay_gpio_control" },
        )

        val smt97Swapped = BundledProfileFixtures.bundledById.getValue("zx-smt97").rawYaml
            .replace("  relay_gpio_control:\n    - 4\n    - 5", "  relay_gpio_control:\n    - 3\n    - 2")
        val smt97Doc = requireNotNull(ProfileYaml.parse(smt97Swapped).document)
        assertTrue(
            ProfileValidator.validate(smt97Doc, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "hardware.relay_gpio_control" },
        )
    }

    @Test fun s9eMatchesS9AndroidAndSmatekNavbarWithoutCollidingWithGenericRk3566() {
        // Bare generic rk3566_r (and even rk3566_r with smatek navbar but no S9_Android_*) stays generic.
        assertEquals("generic", resolve(DeviceFacts("rk3566_r", "rk3566_r", "", smatekShowNavigationBar = "")).profile.id)
        assertEquals("generic", resolve(DeviceFacts("rk3566_r", "rk3566_r", "", smatekShowNavigationBar = "true")).profile.id)
        // Non-S9E product_version starting with s9 (e.g. s900) must not match s9e.
        assertEquals("generic", resolve(DeviceFacts("rk3566_r", "rk3566_r", "S900_1.0", smatekShowNavigationBar = "")).profile.id)
        // NSPanel Pro carries persist.smatek.show.navigationbar too, and must stay nspanel-pro.
        assertEquals("nspanel-pro", resolve(DeviceFacts("PX30_EVB", "px30_evb", "NSPanel120P_4.0.12", smatekShowNavigationBar = "true")).profile.id)

        // Real S9E identities resolve to s9e, with the compound S9_Android_* + smatek navbar rule winning priority 935.
        val s9eDoc = BundledProfileFixtures.bundledById.getValue("s9e").document
        val compound = s9eDoc.match.any.first { it.priority == 935 }
        assertTrue(compound.all.any { it.field == io.panelassistant.android.device.profile.ProfileFact.SMATEK_SHOW_NAVIGATIONBAR })
        val withNavbar = DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.1.0", smatekShowNavigationBar = "true")
        val withoutNavbar = DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.0.2", smatekShowNavigationBar = "")
        assertEquals(935, s9eDoc.matchedRule(withNavbar)?.priority)
        assertEquals(930, s9eDoc.matchedRule(withoutNavbar)?.priority)

        for (facts in listOf(
            DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.0.2", smatekShowNavigationBar = ""),
            DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.1.0", smatekShowNavigationBar = "true"),
            DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.0.2", smatekShowNavigationBar = "false"),
        )) {
            val profile = resolve(facts).profile
            assertEquals("$facts", "s9e", profile.id)
            assertTrue("$facts", profile.hasCht8305)
            assertEquals("$facts", "Ambient light", profile.lightTech)
            assertEquals("$facts", "Radar (GPIO18)", profile.proximityTech)
            assertEquals("$facts", 18, profile.proximityGpio)
            // psensor@46/proximity@47 are disabled, so no ps_stk3a5x binds (sysfs STK false), while the
            // eventless HAL stub and an I2C bus can both be present. The radar stays the presence source.
            assertEquals(
                "$facts",
                ProximityAcquisition.GPIO,
                proximityAcquisition(
                    hasVi530x = profile.hasVi530x,
                    proximityGpio = profile.proximityGpio,
                    hasHal = true,
                    hasStkRaw = false,
                    hasStkI2c = true,
                ),
            )
            assertEquals("$facts", 147, profile.buttonLedGpioBase)
            assertEquals("$facts", "/sys/class/strelay", profile.relayBase)
            assertEquals("$facts", listOf("/sys/class/st_relay"), profile.relayBaseFallbacks)
            assertEquals("$facts", 2, profile.relayCount)
            assertEquals("$facts", ScreenOff.SU_BLPOWER, profile.screenOff)
            assertEquals("$facts", 4, profile.evdevButtons.size)
            assertTrue(
                "$facts",
                profile.tameVendorCandidates.any { it.pkg == "com.DeviceTest" && !it.defaultTame },
            )
        }

        assertTrue("sensor.android" in s9eDoc.requires.drivers)
        assertTrue("sensor.gpio-proximity" in s9eDoc.requires.drivers)
        assertTrue("relay.gpio-button-led" in s9eDoc.requires.drivers)
        val limitations = s9eDoc.metadata.limitations
        assertTrue(
            limitations.any {
                "1.0.2" in it && "1.1.0" in it && "st_relay" in it && "st-relay-timer" in it &&
                    "boot.img" in it && "ralaysave" in it && "uboot.img" in it
            },
        )
        assertTrue(
            limitations.any {
                "1.1.0" in it && "smatekrepair" in it && "user_reboot_count" in it &&
                    "uboot.img" in it && "5555" in it
            },
        )
        assertTrue(
            limitations.any {
                "psensor@46" in it && "eventless" in it && "TYPE_PROXIMITY" in it &&
                    "gpio18" in it && "gpio153=1" in it && "0 far / 1 near" in it && "adaptive calibration" in it
            },
        )
        assertTrue(
            limitations.any {
                "rootcmdservice" in it && "Awinic Smart-PA" in it &&
                    "gpio147..150" in it && "gpio113" in it && "lazy root fallback" in it
            },
        )
        assertTrue(
            limitations.any {
                "storage_detection.sh" in it && "persist.storage.reset=1" in it &&
                    "100 MB" in it && "180 s" in it && "242.5 MB" in it
            },
        )
        assertTrue(
            limitations.any {
                "s9_Android_24052217" in it && "RKUpdateService" in it &&
                    "RKDeviceAgingTest" in it && "StressTest" in it
            },
        )

        // Because s9e declares relay_count=2, pinning s9e is accepted on S9E identities and refused on non-S9E boards.
        for ((facts, accepted) in listOf(
            DeviceFacts("px30_evb", "px30_evb", "NSPanel120P_4.0.12") to false,
            DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.1.0", smatekShowNavigationBar = "true") to true,
        )) withRegistry(facts) { registry ->
            val ref = BundledProfileFixtures.bundledById.getValue("s9e").let { ProfileRef(it.document.id, it.rawSha256) }
            val selected = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)
            assertEquals("$facts $selected", accepted, selected is ProfileMutation.Success)
        }
    }

    @Test fun tpa10PreservesHalVi5300ProximityStreamsBothSwitchesAndRecordsIcmpLimitation() {
        val resolved = resolve(DeviceFacts("TPA10", "tpa10", "rk30sdk"))
        val profile = resolved.profile
        assertEquals("tpa10", profile.id)
        // Kernel VI5300 surfaces through Android SensorManager; do not switch TPA10 to /dev/vi530x.
        assertFalse(profile.hasVi530x)
        assertEquals("Time-of-Flight (VI5300)", profile.proximityTech)
        assertEquals(
            ProximityAcquisition.ANDROID_HAL,
            proximityAcquisition(
                hasVi530x = profile.hasVi530x,
                proximityGpio = profile.proximityGpio,
                hasHal = true,
            ),
        )
        // KC_CTL1/2 and EFR32 Zigbee stay untouched.
        assertNull(profile.relayBase)
        assertTrue(profile.relayGpioControl.isEmpty())
        assertNull(profile.zigbeeGatewayDir)

        // Both switches share /dev/input/event8 ungrabbed and stream through EvdevStreamSession.
        val serverReplies = "OK\nOK\nOK\nOK\nOK\nSW 14 1\nSW 14 0\nSW 9 1\nSW 9 0\n"
        val sent = ByteArrayOutputStream()
        val emitted = mutableListOf<String>()
        EvdevStreamSession.run(
            buttons = profile.evdevButtons,
            input = ByteArrayInputStream(serverReplies.toByteArray(Charsets.US_ASCII)),
            output = sent,
        ) { emitted += it }
        assertEquals(
            listOf("KEYCODE_MUTE", "KEYCODE_MUTE", "KEYCODE_CAMERA_COVER", "KEYCODE_CAMERA_COVER"),
            emitted,
        )
        assertTrue(sent.toString("US-ASCII").contains("WATCH /dev/input/event8 0\n"))

        // Home Assistant button descriptor advertises the camera-cover switch alongside mute.
        val descriptor = PanelAssistantChannelCatalog.buttonDescriptor(
            profile.evdevButtons.mapTo(linkedSetOf()) { it.eventType },
        )
        val choiceCodes = descriptor.choices.orEmpty().map { it.code }.toSet()
        assertTrue("keycode_mute" in choiceCodes)
        assertTrue("keycode_camera_cover" in choiceCodes)

        // Profile documents icmp_echo_ignore_all=1 in metadata.limitations.
        val limitations = BundledProfileFixtures.bundledById.getValue("tpa10").document.metadata.limitations
        assertTrue(limitations.any { "icmp_echo_ignore_all=1" in it })
    }

    private class FakeGpio(private val available: Boolean = true, val unreadable: MutableSet<Int> = mutableSetOf()) : GpioControl {
        val writes = mutableListOf<Pair<Int, Boolean>>()
        val state = mutableMapOf<Int, Boolean>()
        override fun available() = available
        override fun write(gpio: Int, on: Boolean): Boolean { writes += gpio to on; state[gpio] = on; return true }
        override fun read(gpio: Int): Boolean? = if (gpio in unreadable) null else state[gpio] ?: false
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile = withRegistry(facts) { it.resolveForStartup() }

    private fun <T> withRegistry(facts: DeviceFacts, body: (RuntimeProfileRegistry) -> T): T {
        val filesDir = scratchDirectory("profile-refresh").toFile()
        return try {
            body(
                RuntimeProfileRegistry(
                    filesDir = filesDir,
                    preferences = MemoryPreferences(),
                    bundledLoader = BundledProfileFixtures::rawByName,
                    facts = facts,
                    coreVersion = BuildConfig.VERSION_NAME,
                    clock = { 1_000L },
                ),
            )
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private class MemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
            return true
        }
    }

    private companion object {
        val SMT1019 = DeviceFacts("rk3576_u", "WF2489T", "", "UQ1A.240205.004.B1")
        val SMT156_EXACT = DeviceFacts("rk3566_t", "rk3566_t", "", "ZX-SMT156-R128V1.2A-15.6-J4.58-20260415")
    }
}
