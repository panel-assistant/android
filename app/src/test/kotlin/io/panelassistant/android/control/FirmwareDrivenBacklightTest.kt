package io.panelassistant.android.control

import android.content.ContextWrapper
import io.panelassistant.android.device.BacklightRoute
import io.panelassistant.android.device.profile.BundledProfileFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * android #231: on a panel whose firmware drives the backlight node from Android's brightness setting, a
 * Home Assistant brightness change must move the node once. Android ramps the node to every changed
 * setting; an extra node write jumped ahead of that ramp and the ramp pulled it back, a visible flicker
 * (measured on an NSPanel 86 on 2026-12-09: the node went 32 → 255 → 35 → … → 255 for one change).
 *
 * The panel is built the way the running service builds it, from the shipped profile, and driven the way
 * the screen light's command reaches it ([ScreenCommandPolicy.executeOn] with the controller's own
 * `trySetBrightness`, as PanelCommandDispatcher wires it).
 */
class FirmwareDrivenBacklightTest {

    /** A panel with a root helper over a 0..255 node and an Android that drives the node from the setting.
     *  [moves] lists every movement of the node and who started it. Android's ramp to a changed setting is
     *  one movement; a helper write is always its own, because on the panel it lands while that ramp is
     *  still running, even when it names the ramp's final value. */
    private class Panel(start: Int = 200, private val androidMinimum: Int = 10) {
        var node = start
            private set
        val moves = mutableListOf<String>()
        private val replies = mutableMapOf<String, String>()

        fun move(by: String, level: Int) {
            node = level
            moves += "$by:$level"
        }

        /** The firmware dims the node behind Android's back; the setting keeps its value. */
        fun firmwareDim(level: Int) { node = level }

        val setting = object : BrightnessSetting {
            var value: Int? = start
            override fun write(value: Int): Boolean {
                // Android moves the node only when the setting changes, and never below its own minimum.
                if (value != this.value) move("android", maxOf(value, androidMinimum))
                this.value = value
                return true
            }
            override fun read(): Int? = value
        }

        val daemon = FakeDaemon(replies, onSend = { cmd ->
            when {
                cmd == "BLREAD" -> replies[cmd] = "$node 255"
                cmd.startsWith("BLSET ") -> {
                    cmd.removePrefix("BLSET ").toIntOrNull()?.let { move("helper", it) }
                    replies[cmd] = "OK"
                }
            }
        })
    }

    private fun brightnessFor(profileId: String, panel: Panel): BrightnessController {
        val profile = BundledProfileFixtures.bundledById.getValue(profileId).profile()
        return BrightnessController(object : ContextWrapper(null) {}, panel.daemon, BacklightScale.forProfile(profile), panel.setting)
    }

    /** One Home Assistant `light.turn_on` with a brightness, on a lit panel. */
    private fun turnOn(screen: ScreenController, brightness: BrightnessController, level: Int) {
        val command = ScreenCommandPolicy.parse(io.panelassistant.android.panelassistant.CommandValue.Light(true, level))
        val delivered = ScreenCommandPolicy.executeOn(
            command,
            ensureOn = screen::ensureOn,
            setBrightness = brightness::trySetBrightness,
            commandedLevel = brightness::getCommanded,
            noteLevel = screen::noteLevel,
            publish = {},
        )
        assertTrue(delivered)
    }

    private fun screenFor(profileId: String, panel: Panel, brightness: BrightnessController, power: FakeScreenPower = FakeScreenPower()) =
        ScreenController(
            brightness, power, FakeRootShell(available = false), panel.daemon, FakeWakeTap(),
            BundledProfileFixtures.bundledById.getValue(profileId).profile().screenOff,
            nap = {},
        )

    @Test fun gen2BrightnessStepsMoveTheNodeOncePerChange() {
        val panel = Panel(start = 255)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        for (level in listOf(30, 255, 30)) turnOn(screen, brightness, level)
        assertEquals(listOf("android:30", "android:255", "android:30"), panel.moves)
        assertEquals("the reported level follows the command", 30, brightness.getCommanded())
    }

    @Test fun everyProfileThatDeclaresTheSettingRouteLeavesAChangedLevelToTheFirmware() {
        val declared = BundledProfileFixtures.bundled
            .filter { it.profile().backlightRoute == BacklightRoute.SETTING }
            .map { it.document.id }
            .toSet()
        // Measured on 2026-12-09 for the NSPanel 86, TPA10 and WF1589T; the Gen2 from its owner's report.
        assertEquals(setOf("nspanel-pro", "nspanel-pro-gen2", "tpa10", "wf1589t"), declared)
        for (id in declared) {
            val panel = Panel(start = 255)
            val brightness = brightnessFor(id, panel)
            val screen = screenFor(id, panel, brightness)
            turnOn(screen, brightness, 30)
            turnOn(screen, brightness, 255)
            assertTrue("$id: ${panel.moves}", panel.moves.none { it.startsWith("helper:") })
            assertEquals("$id: ${panel.moves}", 2, panel.moves.size)
        }
    }

    @Test fun profilesWithoutTheSettingRouteStillWriteTheNode() {
        // Shelly, Portal, S9E, ZX and generic panels: nothing says their firmware follows the setting, so the
        // node write stays as it was (on a panel with no helper it reaches nothing either way).
        val others = BundledProfileFixtures.bundled.filter { it.profile().backlightRoute == BacklightRoute.NODE }
        assertTrue(others.any { it.document.id.startsWith("shelly-") })
        for (loaded in others) {
            val id = loaded.document.id
            val panel = Panel(start = 255, androidMinimum = 0)
            val brightness = brightnessFor(id, panel)
            brightness.setBrightness(30)
            // Android's push lands first and the helper's write after it, so the node takes two moves only
            // when a profile curve gives them different values; it always receives the helper write.
            assertTrue("$id: ${panel.daemon.sent}", panel.daemon.sent.any { it.startsWith("BLSET ") })
        }
    }

    @Test fun anUnchangedLevelStillUndoesAFirmwareDim() {
        // Android drives the node only on a change, so the same level again goes to the node.
        val panel = Panel(start = 255)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        turnOn(screen, brightness, 200)
        panel.firmwareDim(5)
        turnOn(screen, brightness, 200)
        assertEquals(listOf("android:200", "helper:200"), panel.moves)
        assertEquals(200, panel.node)
    }

    @Test fun gen2BrightnessZeroOffStillReachesZeroAndItsWakeIsOneMove() {
        // Android never drives the node below its own minimum, so the brightness-zero off needs the node write.
        val panel = Panel(start = 200)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        assertEquals(io.panelassistant.android.device.ScreenOff.BRIGHTNESS_ZERO, BundledProfileFixtures.bundledById.getValue("nspanel-pro-gen2").profile().screenOff)

        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        assertEquals(0, panel.node)
        // Kept dark: maintainBrightnessZeroOff's re-assertion of an unchanged 0 still writes the node.
        panel.firmwareDim(10)
        brightness.setBrightnessRaw(0)
        assertEquals(0, panel.node)

        panel.moves.clear()
        turnOn(screen, brightness, 180)
        assertTrue("the wake is Android's alone: ${panel.moves}", panel.moves.none { it.startsWith("helper:") })
        assertEquals(180, panel.node)
    }
}
