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
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The ZX-SMT156 switches its two relays on the same vendor /dev/gpio_control ioctl as the SMT97T, on its own
 * pins: relay 1 (IN1) is GPIO 3 and relay 2 (IN2) is GPIO 2. Both boards report rk3566_t, so the relays are
 * driven only on a live ZX-SMT156 build string, and GPIO 0/1 (the IO-1/IO-2 inputs) are never touched.
 */
class ZxSmt156RelayTest {

    @Test fun smt156BuildStringGetsTwoRelaysOnGpio3And2() {
        val resolved = resolve(SMT156)
        assertEquals("zx-smt156", resolved.profile.id)
        val gpio = FakeGpio()
        val relay = RelayController(resolved.profile, FakeRootShell(), gpioControl = gpio, buildDisplay = { SMT156.buildDisplay }, buildDevice = { "rk3566_t" })
        assertEquals(2, relay.count())
        assertTrue(relay.set(1, true))
        assertTrue(relay.set(2, false))
        assertFalse(relay.set(3, true))
        assertEquals(listOf(3 to true, 2 to false), gpio.writes)
        gpio.state[2] = true
        assertEquals(true, relay.read(2))
        assertTrue("the IO-1/IO-2 lines are not relays", gpio.writes.none { it.first in setOf(0, 1) })
    }

    // Same profile (it matches any rk3566_t), but without the SMT156 build string nothing is switched.
    @Test fun otherRk3566BuildsKeepTheProfileWithoutRelays() {
        for (live in listOf("", "rk3566_t-userdebug 13", "ZX-SMT1560-R1", "zx-smt156")) {
            val gpio = FakeGpio()
            val relay = RelayController(resolve(DeviceFacts("rk3566_t", "rk3566_t", "", live)).profile, FakeRootShell(),
                gpioControl = gpio, buildDisplay = { live }, buildDevice = { "rk3566_t" })
            assertEquals(live, 0, relay.count())
            assertFalse(relay.set(1, true))
            assertTrue(gpio.writes.isEmpty())
        }
    }

    @Test fun mappingsAreBoundToTheirOwnBoard() {
        assertTrue(GpioControlRelays.boardMatches(listOf(3, 2), "rk3566_t", "ZX-SMT156-R128V1.2B"))
        assertTrue(GpioControlRelays.boardMatches(listOf(4, 5), "rk3566_t", "ZX-SMT97-R128V1.2A"))
        assertFalse(GpioControlRelays.boardMatches(listOf(4, 5), "rk3566_t", "ZX-SMT156-R128V1.2B"))
        assertFalse(GpioControlRelays.boardMatches(listOf(3, 2), "rk3566_t", "ZX-SMT97-R128V1.2A"))
        assertFalse(GpioControlRelays.boardMatches(listOf(2, 3), "rk3566_t", "ZX-SMT156-R128V1.2B"))
        assertFalse(GpioControlRelays.boardMatches(listOf(3, 2), "rk3568_r", "ZX-SMT156-R128V1.2B"))
    }

    @Test fun theShippedMappingValidatesAndAlteredOnesDoNot() {
        val shipped = BundledProfileFixtures.bundledById.getValue("zx-smt156")
        assertTrue(ProfileValidator.validate(shipped.document, BuildConfig.VERSION_NAME, bundled = true).none { it.path == "hardware.relay_gpio_control" })
        for (mapping in listOf("    - 2\n    - 3", "    - 0\n    - 1", "    - 3\n    - 4")) {
            val altered = shipped.rawYaml.replace("  relay_gpio_control:\n    - 3\n    - 2", "  relay_gpio_control:\n$mapping")
            assertTrue(altered != shipped.rawYaml)
            val document = requireNotNull(ProfileYaml.parse(altered).document)
            val issues = ProfileValidator.validate(document, BuildConfig.VERSION_NAME, bundled = true)
            assertTrue("$mapping $issues", issues.any { it.path == "hardware.relay_gpio_control" })
        }
        // An imported copy, even of the reviewed mapping, never drives these relays.
        val imported = requireNotNull(ProfileYaml.parse(shipped.rawYaml.replace("id: zx-smt156", "id: imported-smt156")).document)
        assertTrue(ProfileValidator.validate(imported, BuildConfig.VERSION_NAME, bundled = false).any { it.path == "hardware.relay_gpio_control" })
    }

    private class FakeGpio : GpioControl {
        val writes = mutableListOf<Pair<Int, Boolean>>()
        val state = mutableMapOf<Int, Boolean>()
        override fun available() = true
        override fun write(gpio: Int, on: Boolean): Boolean { writes += gpio to on; state[gpio] = on; return true }
        override fun read(gpio: Int): Boolean? = state[gpio] ?: false
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val filesDir = scratchDirectory("smt156-relay").toFile()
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
        // The firmware named in the profile's tested_firmware; the owner's own getprop goes in the issue.
        val SMT156 = DeviceFacts("rk3566_t", "rk3566_t", "", "ZX-SMT156-R128V1.2B")
    }
}
