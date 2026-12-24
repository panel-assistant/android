package io.panelassistant.android.control

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.ResolvedProfile
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.hardware.GpioControl
import io.panelassistant.android.hardware.GpioControlRelays
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ZX-SMT156 IO-1/IO-2 terminals are indices 0 and 1 on the same vendor `/dev/gpio_control` ioctl as its
 * relays. The io_control driver claims both lines as outputs at boot and a read returns the level it drives (checked
 * on J4.58, confirmed by the vendor), so they are offered as two digital outputs (switches), under their own channel
 * family and on the same boards as the relays.
 */
class ZxSmt156OutputTest {

    @Test fun profileDeclaresIo1AndIo2AsOutputsApartFromTheRelays() {
        val profile = resolve(SMT156_EXACT).profile
        assertEquals("zx-smt156", profile.id)
        assertEquals(listOf(0, 1), profile.outputGpioControl)
        assertEquals(GpioControlRelays.SMT_DIGITAL_IO_GPIOS, profile.outputGpioControl)
        assertEquals(listOf(3, 2), profile.relayGpioControl)
        // No other bundled profile declares gpio_control outputs.
        for (source in BundledProfileFixtures.bundled.filter { it.document.id != "zx-smt156" }) {
            assertTrue(source.document.id, source.document.hardware.outputGpioControl.isEmpty())
        }
    }

    @Test fun outputsDriveIndices0And1AndTheRelaysKeepIndices3And2() {
        val gpio = FakeGpio()
        val relay = controller(SMT156_EXACT, gpio)
        assertEquals(2, relay.outputCount())
        assertEquals(2, relay.count())

        assertTrue(relay.outputSet(1, true))
        assertTrue(relay.outputSet(2, false))
        assertFalse(relay.outputSet(0, true))
        assertFalse(relay.outputSet(3, true))
        assertEquals(listOf(0 to true, 1 to false), gpio.writes)
        assertEquals(true, relay.outputRead(1))
        assertEquals(false, relay.outputRead(2))
        assertNull(relay.outputRead(3))

        gpio.writes.clear()
        assertTrue(relay.set(1, true))
        assertTrue(relay.set(2, true))
        assertEquals("relays never touch IO-1/IO-2", listOf(3 to true, 2 to true), gpio.writes)
    }

    @Test fun outputsFailClosedUntilTheNodeAndEveryOutputRead() {
        val absent = FakeGpio(available = false)
        val withoutNode = controller(SMT156_EXACT, absent)
        assertEquals(0, withoutNode.outputCount())
        assertFalse(withoutNode.outputSet(1, true))
        assertNull(withoutNode.outputRead(1))
        assertTrue(absent.writes.isEmpty())

        // One unreadable output leaves the count unknown; it is offered once both read back.
        val flaky = FakeGpio(unreadable = mutableSetOf(1))
        val recovering = controller(SMT156_EXACT, flaky)
        assertEquals(0, recovering.outputCount())
        assertFalse(recovering.outputSet(2, true))
        flaky.unreadable.clear()
        assertEquals(2, recovering.outputCount())
        assertTrue(recovering.outputSet(2, true))
        assertEquals(listOf(1 to true), flaky.writes)
    }

    @Test fun outputsFollowTheRelaysAcrossSmt156Firmware() {
        for (display in listOf(
            SMT156_EXACT.buildDisplay,
            "ZX-SMT156-R128V1.2B-15.6-GG-J4.79U-20250926",
            "ZX-SMT156-R128V1.2A",
            "zx-smt156-r128v1.2b",
        )) {
            val facts = SMT156_EXACT.copy(buildDisplay = display)
            val gpio = FakeGpio()
            val relay = controller(facts, gpio)
            assertEquals(display, 2, relay.count())
            assertEquals(display, 2, relay.outputCount())
            assertTrue(display, relay.outputSet(2, true))
            assertEquals(display, listOf(1 to true), gpio.writes)
        }
    }

    @Test fun outputsAreRefusedOnEveryOtherBoardAndBuild() {
        val profile = resolve(SMT156_EXACT).profile
        for ((device, display) in listOf(
            "rk3566_t" to "ZX-SMT97-R128V1.2A-GG-9.7-J4.62-20250106",
            "rk3566_t" to "ZX-SMT1560-R128V1.0",
            "rk3566_t" to "ZX-SMT156",
            "rk3566_t" to "",
            "wf1589t" to SMT156_EXACT.buildDisplay,
        )) {
            val gpio = FakeGpio()
            val guarded = RelayController(profile, FakeRootShell(), gpioControl = gpio, buildDisplay = { display }, buildDevice = { device })
            assertEquals("$device/$display", 0, guarded.outputCount())
            assertFalse("$device/$display", guarded.outputSet(1, true))
            assertNull("$device/$display", guarded.outputRead(1))
            assertTrue("$device/$display", gpio.writes.isEmpty())
        }
        // The SMT1019 shares the relay indices but has no reviewed outputs.
        val smt1019 = BundledProfileFixtures.bundledById.getValue("smt1019").profile()
        assertTrue(smt1019.outputGpioControl.isEmpty())
        assertFalse(GpioControlRelays.outputBoardMatches("smt1019", listOf(0, 1), "wf2489t", ""))
    }

    @Test fun validatorAcceptsOnlyTheReviewedShippedOutputMapping() {
        val shipped = BundledProfileFixtures.bundledById.getValue("zx-smt156")
        assertTrue(
            ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = true)
                .none { it.path == "hardware.output_gpio_control" },
        )
        // An imported copy, even of the reviewed mapping, is refused.
        assertTrue(
            ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = false)
                .any { it.path == "hardware.output_gpio_control" },
        )
        // Swapped, foreign or relay-overlapping indices are refused.
        for (mapping in listOf("    - 1\n    - 0", "    - 4\n    - 5", "    - 0\n    - 3", "    - 0")) {
            val altered = shipped.rawYaml.replace("  output_gpio_control:\n    - 0\n    - 1", "  output_gpio_control:\n$mapping")
            assertTrue(mapping, altered != shipped.rawYaml)
            val document = requireNotNull(ProfileYaml.parse(altered).document)
            assertTrue(
                mapping,
                ProfileValidator.validate(document, BuildConfig.VERSION_NAME, bundled = true)
                    .any { it.path == "hardware.output_gpio_control" },
            )
        }
        // Another shipped profile cannot borrow the mapping.
        val smt1019 = BundledProfileFixtures.bundledById.getValue("smt1019").rawYaml
            .replace("  relay_gpio_control:\n    - 3\n    - 2", "  relay_gpio_control:\n    - 3\n    - 2\n  output_gpio_control:\n    - 0\n    - 1")
        val borrowed = requireNotNull(ProfileYaml.parse(smt1019).document)
        assertTrue(
            ProfileValidator.validate(borrowed, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "hardware.output_gpio_control" },
        )
    }

    @Test fun outputsAreSwitchesOfTheirOwnFamily() {
        val output = requireNotNull(PanelAssistantChannelCatalog.describe("output2"))
        assertEquals(
            listOf("switch", "output", "output", "2", "output2", "BOOLEAN"),
            listOf(output.platform, output.translationKey, output.family, output.index.toString(), output.uniqueSuffix, output.kind.name),
        )
        assertNull(PanelAssistantChannelCatalog.describe("output0"))
        // The relays keep their own family.
        assertEquals("relay", requireNotNull(PanelAssistantChannelCatalog.describe("relay1")).family)
    }

    private fun controller(facts: DeviceFacts, gpio: FakeGpio) = RelayController(
        resolve(facts).profile,
        FakeRootShell(),
        gpioControl = gpio,
        buildDisplay = { facts.buildDisplay },
        buildDevice = { facts.device },
    )

    private class FakeGpio(private val available: Boolean = true, val unreadable: MutableSet<Int> = mutableSetOf()) : GpioControl {
        val writes = mutableListOf<Pair<Int, Boolean>>()
        val state = mutableMapOf<Int, Boolean>()
        override fun available() = available
        override fun write(gpio: Int, on: Boolean): Boolean { writes += gpio to on; state[gpio] = on; return true }
        override fun read(gpio: Int): Boolean? = if (gpio in unreadable) null else state[gpio] ?: false
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val filesDir = scratchDirectory("zx-smt156-outputs").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = filesDir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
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
        val SMT156_EXACT = DeviceFacts("rk3566_t", "rk3566_t", "", "ZX-SMT156-R128V1.2A-15.6-J4.58-20260415")
    }
}
