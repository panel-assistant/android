package io.panelassistant.android.control

import android.content.ContextWrapper
import io.panelassistant.android.device.BacklightRoute
import io.panelassistant.android.device.profile.BundledProfileFixtures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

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

    // A wake that never confirms retries rather than returning; bound it so it fails as a test.
    @get:Rule val timeout: Timeout = Timeout.seconds(60)

    /** A panel with a root helper over a 0..255 node and an Android that drives the node from the setting.
     *  [moves] lists every movement of the node and who started it. Android's ramp to a changed target is
     *  one movement and runs after the write returns, so the node reaches it only at [settle]; a helper
     *  write is its own movement and lands at once, which on the panel is while that ramp is running. */
    private class Panel(start: Int = 200, val androidMinimum: Int = 10) {
        var node = start
            private set
        val moves = mutableListOf<String>()
        private val replies = mutableMapOf<String, String>()
        private var androidTarget = maxOf(start, androidMinimum)
        private var ramp: Int? = null

        /** Android's running ramp reaches its target. */
        fun settle() {
            ramp?.let { node = it }
            ramp = null
        }

        /** The firmware dims the node behind Android's back; the setting keeps its value. */
        fun firmwareDim(level: Int) { node = level }

        val setting = object : BrightnessSetting {
            var value: Int? = start
            override fun write(value: Int): Boolean {
                // Android ramps the node only when its target changes, and never below its own minimum.
                val target = maxOf(value, androidMinimum)
                if (target != androidTarget) {
                    androidTarget = target
                    ramp = target
                    moves += "android:$target"
                }
                this.value = value
                return true
            }
            override fun read(): Int? = value
        }

        val daemon = FakeDaemon(replies, onSend = { cmd ->
            when {
                cmd == "BLREAD" -> replies[cmd] = "$node 255"
                cmd.startsWith("BLSET ") -> {
                    cmd.removePrefix("BLSET ").toIntOrNull()?.let { node = it; moves += "helper:$it" }
                    replies[cmd] = "OK"
                }
            }
        })
    }

    private fun brightnessFor(profileId: String, panel: Panel): BrightnessController {
        val profile = BundledProfileFixtures.bundledById.getValue(profileId).profile()
        return BrightnessController(
            object : ContextWrapper(null) {}, panel.daemon, BacklightScale.forProfile(profile), panel.setting,
            androidMinimumSource = { panel.androidMinimum },
        )
    }

    /** One Home Assistant `light.turn_on` with a brightness, then Android's ramp runs to its end. */
    private fun turnOn(panel: Panel, screen: ScreenController, brightness: BrightnessController, level: Int) {
        val command = ScreenCommandPolicy.parse(io.panelassistant.android.panelassistant.CommandValue.Light(true, level))
        val delivered = ScreenCommandPolicy.executeOn(
            command,
            ensureOn = screen::ensureOn,
            setBrightness = brightness::trySetBrightness,
            commandedLevel = brightness::getCommanded,
            noteLevel = screen::noteLevel,
            publish = {},
        )
        assertTrue("the screen command was delivered", delivered)
        panel.settle()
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
        for (level in listOf(30, 255, 30)) turnOn(panel, screen, brightness, level)
        assertEquals(listOf("android:30", "android:255", "android:30"), panel.moves)
        assertEquals("the reported level follows the command", 30, brightness.getCommanded())
    }

    @Test fun everyProfileThatDeclaresTheSettingRouteLeavesAChangedLevelToTheFirmware() {
        val declared = BundledProfileFixtures.bundled
            .filter { it.profile().backlightRoute == BacklightRoute.SETTING }
            .map { it.document.id }
            .toSet()
        // Measured on 2026-12-09 for the NSPanel 86, TPA10 and WF1589T; the Gen2 from its owner's report; Portal+
        // Gen 1 from a firmware reading of its 60 hardware floor with Android software dimming below it; the Fire HD 10
        // (trona) from a firmware reading: no /sys/class/backlight node, Settings.System brightness 3..255.
        assertEquals(
            setOf("amazon-fire-hd-10-trona", "meta-portal-plus-gen1", "nspanel-pro", "nspanel-pro-gen2", "tpa10", "wf1589t"),
            declared,
        )
        for (id in declared) {
            val panel = Panel(start = 255)
            val brightness = brightnessFor(id, panel)
            val screen = screenFor(id, panel, brightness)
            turnOn(panel, screen, brightness, 30)
            turnOn(panel, screen, brightness, 255)
            assertTrue("$id: ${panel.moves}", panel.moves.none { it.startsWith("helper:") })
            assertEquals("$id: ${panel.moves}", 2, panel.moves.size)
        }
    }

    @Test fun profilesWithoutTheSettingRouteStillWriteTheNode() {
        // Shelly, the other Portals, S9E, ZX and generic panels: nothing says their firmware follows the setting, so the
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
        turnOn(panel, screen, brightness, 200)
        panel.firmwareDim(5)
        turnOn(panel, screen, brightness, 200)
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
        // Android's ramp then settles on its minimum; maintainBrightnessZeroOff's re-assertion of an unchanged
        // 0 still writes the node.
        panel.settle()
        assertEquals(10, panel.node)
        brightness.setBrightnessRaw(0)
        assertEquals(0, panel.node)

        // The wake reads the node back before Android's ramp has moved it, so leaving 0 writes the node once;
        // the brightness that follows is a change between lit levels and is Android's.
        panel.moves.clear()
        turnOn(panel, screen, brightness, 180)
        assertEquals(listOf("android:200", "helper:200", "android:180"), panel.moves)
        assertEquals(180, panel.node)
    }

    @Test fun gen2ExplicitOnRelightsADarkNodeWhoseSettingIsStillLit() {
        // Something outside the app darkened the node and left the setting at 200. The ON wakes through the
        // brightness fallback, whose level is a change between lit settings; the node is dark, so the wake
        // must write it to be confirmed.
        val panel = Panel(start = 200)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        panel.firmwareDim(0)
        turnOn(panel, screen, brightness, 180)
        assertTrue("the wake wrote the dark node: ${panel.moves}", panel.moves.any { it.startsWith("helper:") })
        assertEquals("android:180", panel.moves.last())
        assertEquals(180, panel.node)
    }

    @Test fun aChangeWithinAndroidsMinimumStillWritesTheNode() {
        // A raw setting of 1 and a lit node at 5, then a command of 10: Android already targets its minimum
        // of 10 for both settings, so it starts no ramp and only the node write can move the node.
        val panel = Panel(start = 1)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        panel.firmwareDim(5)
        turnOn(panel, screen, brightness, 10)
        assertEquals(listOf("helper:10"), panel.moves)
        assertEquals(10, panel.node)
        // From there, a change that moves Android's target is Android's again.
        turnOn(panel, screen, brightness, 40)
        assertEquals(listOf("helper:10", "android:40"), panel.moves)
    }

    @Test fun anUnreadableAndroidMinimumWritesTheNodeAsBefore() {
        val panel = Panel(start = 200)
        val brightness = BrightnessController(
            object : ContextWrapper(null) {}, panel.daemon,
            BacklightScale.forProfile(BundledProfileFixtures.bundledById.getValue("nspanel-pro-gen2").profile()), panel.setting,
            androidMinimumSource = { 255 },
        )
        brightness.setBrightness(100)
        assertEquals(listOf("android:100", "helper:100"), panel.moves)
    }

    @Test fun gen2WakesFromZeroAtAndroidsMinimumWhereNoRampStarts() {
        val panel = Panel(start = 10)
        val brightness = brightnessFor("nspanel-pro-gen2", panel)
        val screen = screenFor("nspanel-pro-gen2", panel, brightness)
        assertEquals(SleepOutcome.APPLIED, screen.sleep())
        panel.settle()
        brightness.setBrightnessRaw(0)
        assertEquals(0, panel.node)

        panel.moves.clear()
        turnOn(panel, screen, brightness, 10)
        // The wake's write, then the command's own write of the same, unchanged level: no ramp to fight.
        assertEquals(listOf("helper:10", "helper:10"), panel.moves)
        assertEquals(10, panel.node)
    }
}
