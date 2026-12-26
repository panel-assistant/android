package io.panelassistant.android.input

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.control.RelayController
import io.panelassistant.android.device.PanelButtonKeys
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.ProfileIssueSeverity
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileProximityKeys
import io.panelassistant.android.device.profile.ProfileRelayInput
import io.panelassistant.android.device.profile.ProfileValidator
import io.panelassistant.android.device.profile.ProfileYaml
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies name-matched Shelly SW input routing and local relay binding through the real
 * [RelayController], without any Home Assistant connection.
 */
class ShellySwLocalRelayTest {
    private fun selectedX2i(): io.panelassistant.android.device.DeviceProfile {
        val directory = scratchDirectory("x2i-sw-input").toFile()
        val prefs = object : ProfilePreferences {
            private val values = mutableMapOf<String, Any?>()
            override fun getString(key: String, default: String) = values[key] as? String ?: default
            override fun getLong(key: String, default: Long) = values[key] as? Long ?: default
            override fun put(vararg values: Pair<String, Any?>): Boolean {
                this.values.putAll(values)
                return true
            }
        }
        return try {
            RuntimeProfileRegistry(
                directory,
                prefs,
                BundledProfileFixtures::rawByName,
                DeviceFacts("Jenna", "Jenna", ""),
                BuildConfig.VERSION_NAME,
                { 1_000L },
            ).resolveForStartup().profile
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `x2i profile binds relay detect scan 87 to relay 1 without declaring bezel buttons`() {
        val profile = selectedX2i()
        assertEquals("shelly-wall-display-x2i", profile.id)
        assertEquals(PanelButtonKeys.NONE, profile.buttonKeys())
        assertTrue(profile.evdevButtons.isEmpty())
        assertEquals(listOf(ProfileRelayInput("relay detect", 87, 1)), profile.relayInputs)
        val doc = BundledProfileFixtures.bundledById.getValue(profile.id).document
        assertTrue("input.android-keys" in doc.requires.drivers)
        assertEquals(doc, ProfileYaml.parse(ProfileYaml.serialize(doc)).document)
    }

    @Test fun `validator rejects invalid, colliding, or relay-less relay_inputs`() {
        val x2i = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-x2i").document
        val missingDriver = x2i.copy(requires = x2i.requires.copy(drivers = x2i.requires.drivers - "input.android-keys"))
        assertTrue(
            ProfileValidator.validate(missingDriver, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "requires.drivers" && it.severity == ProfileIssueSeverity.ERROR },
        )

        val relayOutOfRange = x2i.copy(input = x2i.input.copy(relayInputs = listOf(ProfileRelayInput("relay detect", 87, 3))))
        assertTrue(
            ProfileValidator.validate(relayOutOfRange, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "input.relay_inputs[0].relay" && it.severity == ProfileIssueSeverity.ERROR },
        )

        val duplicate = x2i.copy(
            input = x2i.input.copy(
                relayInputs = listOf(
                    ProfileRelayInput("relay detect", 87, 1),
                    ProfileRelayInput("relay detect", 87, 2),
                ),
            ),
        )
        assertTrue(
            ProfileValidator.validate(duplicate, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "input.relay_inputs[1]" && it.severity == ProfileIssueSeverity.ERROR },
        )

        val noRelays = BundledProfileFixtures.bundledById.getValue("shelly-wall-display-d1").document
        val invalidOnD1 = noRelays.copy(
            requires = noRelays.requires.copy(drivers = noRelays.requires.drivers + "input.android-keys"),
            input = noRelays.input.copy(relayInputs = listOf(ProfileRelayInput("relay detect", 87, 1))),
        )
        assertTrue(
            ProfileValidator.validate(invalidOnD1, BuildConfig.VERSION_NAME, bundled = true)
                .any { it.path == "input.relay_inputs" && it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    @Test fun `sw input toggles relay 1 locally through RelayController while HA is unreachable and never writes at startup`() {
        val sysfs = scratchDirectory("x2i-local-relay").toFile()
        val strelay = File(sysfs, "strelay").apply { mkdirs() }
        val relay1 = File(strelay, "relay1").apply { writeText("0\n") }
        val relay2 = File(strelay, "relay2").apply { writeText("0\n") }
        val profile = selectedX2i()
        val controller = RelayController(
            profile = profile,
            relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
        )
        val reconciled = mutableListOf<Int>()
        val busEvents = mutableListOf<String>()
        val busSub = ButtonBus.subscribe(busEvents::add)
        AccessibilityKeyRouter.configure(profile)
        val binding = LocalRelayBinding(
            readRelay = controller::read,
            setRelay = controller::set,
            onChanged = reconciled::add,
            execute = Runnable::run,
        )
        val sub = AccessibilityKeyRouter.subscribeRelayInputs(profile.relayInputs, binding::trigger)
        try {
            // Startup / attachment must never switch any relay.
            assertEquals("0\n", relay1.readText())
            assertEquals("0\n", relay2.readText())
            assertTrue(reconciled.isEmpty())

            // Unrelated device with the same scan code (e.g. USB keyboard F11) must not switch the relay.
            assertFalse(AccessibilityKeyRouter.dispatch("USB keyboard", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals("0\n", relay1.readText())
            assertTrue(reconciled.isEmpty())

            // Unbound code 88 on relay detect must not switch relay 1 or 2.
            assertFalse(AccessibilityKeyRouter.dispatch("relay detect", 88, down = true, repeatCount = 0, eventType = "KEYCODE_F12"))
            assertEquals("0\n", relay1.readText())
            assertEquals("0\n", relay2.readText())

            // First wired SW pulse toggles relay 1 OFF -> ON and is consumed (never leaks to ButtonBus).
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals("1", relay1.readText().trim())
            assertEquals("0", relay2.readText().trim())
            assertEquals(listOf(1), reconciled)

            // Key repeat and key-up on the SW terminal are consumed without toggling again.
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 1, eventType = "KEYCODE_F11"))
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = false, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals("1", relay1.readText().trim())
            assertEquals(listOf(1), reconciled)

            // Second wired SW pulse toggles relay 1 ON -> OFF.
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals("0", relay1.readText().trim())
            assertEquals(listOf(1, 1), reconciled)

            // Only the unrelated USB keyboard & unbound F12 ever reached ButtonBus; SW pulses did not.
            assertFalse(busEvents.contains("KEYCODE_F11") && busEvents.count { it == "KEYCODE_F11" } > 1)
        } finally {
            sub.close()
            binding.close()
            busSub.close()
            sysfs.deleteRecursively()
        }
    }

    @Test fun `unreadable relay refuses to write and leaves sysfs untouched`() {
        val sysfs = scratchDirectory("x2i-unreadable-relay").toFile()
        val strelay = File(sysfs, "strelay").apply { mkdirs() }
        val relay1 = File(strelay, "relay1").apply { writeText("0\n") }
        File(strelay, "relay2").apply { writeText("0\n") }
        val profile = selectedX2i()
        val controller = RelayController(
            profile = profile,
            relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
        )
        // Resolve topology while readable, then corrupt the node so read-back returns null.
        assertEquals(2, controller.count())
        relay1.writeText("garbage\n")

        val reconciled = mutableListOf<Int>()
        val setCalls = mutableListOf<Pair<Int, Boolean>>()
        val binding = LocalRelayBinding(
            readRelay = controller::read,
            setRelay = { n, on ->
                setCalls += n to on
                controller.set(n, on)
            },
            onChanged = reconciled::add,
            execute = Runnable::run,
        )
        AccessibilityKeyRouter.configure(profile)
        val sub = AccessibilityKeyRouter.subscribeRelayInputs(profile.relayInputs, binding::trigger)
        try {
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertTrue("must never call set() when read-back is null", setCalls.isEmpty())
            assertTrue(reconciled.isEmpty())
            assertEquals("garbage\n", relay1.readText())
        } finally {
            sub.close()
            binding.close()
            sysfs.deleteRecursively()
        }
    }

    @Test fun `attach runs on worker thread and close detaches cleanly`() {
        val sysfs = scratchDirectory("x2i-attach-close").toFile()
        val strelay = File(sysfs, "strelay").apply { mkdirs() }
        val relay1 = File(strelay, "relay1").apply { writeText("0\n") }
        File(strelay, "relay2").apply { writeText("0\n") }
        val profile = selectedX2i()
        val controller = RelayController(
            profile = profile,
            relayFile = { path -> File(sysfs, path.removePrefix("/sys/class/")) },
        )
        val latch = CountDownLatch(1)
        AccessibilityKeyRouter.configure(profile)
        val handle = LocalRelayBinding.attach(
            inputs = profile.relayInputs,
            relay = controller,
            onChanged = { latch.countDown() },
        )
        try {
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertTrue("worker should toggle relay 1 promptly", latch.await(5, TimeUnit.SECONDS))
            assertEquals("1", relay1.readText().trim())
        } finally {
            handle.close()
        }
        // After close, further SW events must not toggle the relay.
        assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
        assertEquals("1", relay1.readText().trim())
        sysfs.deleteRecursively()
    }

    @Test fun `relay input on device B is not shadowed by proximity keys sharing scan code on device A`() {
        val toggled = mutableListOf<Int>()
        val proxEvents = mutableListOf<Float>()
        val prox = AccessibilityKeyRouter.subscribeProximity(
            ProfileProximityKeys("prox-dev", nearCode = 87, farCode = 88),
            emit = proxEvents::add,
        )
        val sub = AccessibilityKeyRouter.subscribeRelayInputs(
            listOf(ProfileRelayInput("relay detect", 87, 1)),
            trigger = toggled::add,
        )
        try {
            // Device B's exact relay binding fires even though device A uses scan code 87 for proximity.
            assertTrue(AccessibilityKeyRouter.dispatch("relay detect", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals(listOf(1), toggled)
            assertTrue(proxEvents.isEmpty())

            // Device A's proximity pulse still fires proximity and does not toggle the relay.
            assertTrue(AccessibilityKeyRouter.dispatch("prox-dev", 87, down = true, repeatCount = 0, eventType = "KEYCODE_F11"))
            assertEquals(listOf(1), toggled)
            assertEquals(listOf(1f), proxEvents)
        } finally {
            sub.close()
            prox.close()
        }
    }

    @Test fun `stop or close during in-flight read refuses to write mains relay`() {
        var stopping = false
        val writes = mutableListOf<Pair<Int, Boolean>>()
        val binding = LocalRelayBinding(
            readRelay = {
                stopping = true
                false
            },
            setRelay = { n, on ->
                writes += n to on
                true
            },
            isStopped = { stopping },
            execute = Runnable::run,
        )
        binding.trigger(1)
        assertTrue("must not write mains relay after stop observed during read", writes.isEmpty())
    }
}
