package io.panelassistant.android.hardware

import io.panelassistant.android.device.profile.ProfileLedSysfs
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantValueTranslation
import io.panelassistant.android.panelassistant.PanelAssistantWireValue
import io.panelassistant.android.state.StateConverger
import io.panelassistant.android.testsupport.PanelRuntimeRig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

internal class SysfsLedControllerTest : PanelRuntimeRig() {
    @get:Rule val temp = TemporaryFolder()

    private fun ledRoot(): File = File(temp.root, "sys-class-leds").apply { mkdirs() }

    private fun ledFile(root: File, device: String, attr: String = "brightness"): File {
        val dir = File(root, device).apply { mkdirs() }
        return File(dir, attr).apply { writeText("0\n") }
    }

    @Test fun `swapped RGB on-off LED writes configured tokens and omits brightness through entity seam`() {
        val root = ledRoot()
        val physRed = ledFile(root, "led_red")
        val physGreen = ledFile(root, "led_green")
        val physBlue = ledFile(root, "led_blue")
        // Profile swaps red and green so writing HA red lights physGreen.
        val config = ProfileLedSysfs(
            red = "/sys/class/leds/led_green/brightness",
            green = "/sys/class/leds/led_red/brightness",
            blue = "/sys/class/leds/led_blue/brightness",
            on = "o",
            off = "c",
        )
        val controller = SysfsLedController(config, ledClassRoot = root, allowRealSysDevices = false)
        assertTrue(controller.available())
        assertEquals(LedBackend.SYSFS, controller.backend())
        assertTrue(controller.colorCapable())
        assertFalse(controller.brightnessCapable())

        val rig = rig(led = controller)
        val states = CopyOnWriteArrayList<StateConverger.Observation>()
        try {
            rig.core.addStateSink { channel, obs -> if (channel == "led") states += obs }
            rig.start()

            // Turn on red with a low brightness request; on/off LED ignores brightness and drives full colour.
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "led", CommandValue.Light(on = true, brightness = 40, rgb = Triple(255, 0, 0))),
            )
            assertEquals("o\n", physGreen.readText())
            assertEquals("c\n", physRed.readText())
            assertEquals("c\n", physBlue.readText())

            val onPayload = JSONObject((states.last() as StateConverger.Observation.Known).payload)
            assertEquals("ON", onPayload.getString("state"))
            assertEquals("rgb", onPayload.getString("color_mode"))
            assertFalse("on/off RGB LED must not report brightness: $onPayload", onPayload.has("brightness"))
            assertEquals(255, onPayload.getJSONObject("color").getInt("r"))
            assertEquals(0, onPayload.getJSONObject("color").getInt("g"))
            assertEquals(0, onPayload.getJSONObject("color").getInt("b"))

            // Turn on yellow (red + green)
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(rig, "led", CommandValue.Light(on = true, rgb = Triple(200, 100, 0))),
            )
            assertEquals("o\n", physGreen.readText())
            assertEquals("o\n", physRed.readText())
            assertEquals("c\n", physBlue.readText())

            // Turn off
            assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "led", CommandValue.Light(on = false)))
            assertEquals("c\n", physGreen.readText())
            assertEquals("c\n", physRed.readText())
            assertEquals("c\n", physBlue.readText())
            assertEquals("OFF", JSONObject((states.last() as StateConverger.Observation.Known).payload).getString("state"))
        } finally {
            rig.close()
        }
    }

    /** Panel Assistant offers a colour picker once a colour arrives, so an LED that never lit must send one too. */
    @Test fun `an RGB LED reports its colour while off and keeps it through off and on`() {
        val root = ledRoot()
        listOf("led_r", "led_g", "led_b").forEach { ledFile(root, it) }
        val rig = rig(
            led = SysfsLedController(
                ProfileLedSysfs(
                    red = "/sys/class/leds/led_r/brightness",
                    green = "/sys/class/leds/led_g/brightness",
                    blue = "/sys/class/leds/led_b/brightness",
                ),
                ledClassRoot = root,
                allowRealSysDevices = false,
            ),
        )
        val states = CopyOnWriteArrayList<StateConverger.Observation>()
        fun assertSent(expected: String) {
            val sent = PanelAssistantValueTranslation.translate(
                PanelAssistantChannelCatalog.describe("led")!!,
                states.last() as StateConverger.Observation.Reportable,
            ) as PanelAssistantWireValue.Known
            assertEquals(JSONObject(expected).toString(), sent.value.toString())
        }
        try {
            rig.config.lastLed = "0,0,0,0,0" // what an earlier version stored for off, with no colour in it
            rig.core.addStateSink { channel, obs -> if (channel == "led") states += obs }
            rig.start()
            assertSent("""{"on":false,"color":{"r":255,"g":255,"b":255}}""")

            submitNative(rig, "led", CommandValue.Light(on = true, rgb = Triple(10, 20, 30)))
            submitNative(rig, "led", CommandValue.Light(on = false))
            assertSent("""{"on":false,"color":{"r":10,"g":20,"b":30}}""")

            submitNative(rig, "led", CommandValue.Light(on = true))
            assertSent("""{"on":true,"brightness":255,"color":{"r":10,"g":20,"b":30},"effect":"none"}""")

            // Black is a colour too: it must not come back as the white of a panel that never chose one.
            submitNative(rig, "led", CommandValue.Light(on = true, rgb = Triple(0, 0, 0)))
            submitNative(rig, "led", CommandValue.Light(on = false))
            assertSent("""{"on":false,"color":{"r":0,"g":0,"b":0}}""")
            submitNative(rig, "led", CommandValue.Light(on = true))
            assertSent("""{"on":true,"brightness":255,"color":{"r":0,"g":0,"b":0},"effect":"none"}""")
        } finally {
            rig.close()
        }
    }

    @Test fun `numeric RGB sysfs LED scales with max and transfer curve`() {
        val root = ledRoot()
        val r = ledFile(root, "led_r")
        val g = ledFile(root, "led_g")
        val b = ledFile(root, "led_b")
        val config = ProfileLedSysfs(
            red = "/sys/class/leds/led_r/brightness",
            green = "/sys/class/leds/led_g/brightness",
            blue = "/sys/class/leds/led_b/brightness",
            max = 100,
        )
        val gamma = TransferCurve.Gamma(2.2)
        val controller = SysfsLedController(config, LedTransfer.curved(gamma), ledClassRoot = root, allowRealSysDevices = false)

        assertTrue(controller.available())
        assertTrue(controller.colorCapable())
        assertTrue(controller.brightnessCapable())
        assertTrue(controller.setRgb(255, 128, 0))
        assertEquals("100\n", r.readText())
        assertEquals("${SysfsLedController.scaleNumeric(gamma.toHardware(128), 100)}\n", g.readText())
        assertEquals("0\n", b.readText())

        assertTrue(controller.off())
        assertEquals("0\n", r.readText())
        assertEquals("0\n", g.readText())
        assertEquals("0\n", b.readText())
    }

    @Test fun `monochrome numeric and on-off sysfs LEDs report brightness-only and on-off states`() {
        val root = ledRoot()
        val monoFile = ledFile(root, "status")

        val numericController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/status/brightness", max = 100),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(numericController.colorCapable())
        assertTrue(numericController.brightnessCapable())
        val numRig = rig(led = numericController)
        val numStates = CopyOnWriteArrayList<StateConverger.Observation>()
        try {
            numRig.core.addStateSink { channel, obs -> if (channel == "led") numStates += obs }
            numRig.start()
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(numRig, "led", CommandValue.Light(on = true, brightness = 128)),
            )
            assertEquals("50\n", monoFile.readText())
            val json = JSONObject((numStates.last() as StateConverger.Observation.Known).payload)
            assertEquals("brightness", json.getString("color_mode"))
            assertEquals(128, json.getInt("brightness"))
            assertFalse("monochrome LED must omit color: $json", json.has("color"))

            submitNative(numRig, "led", CommandValue.Light(on = false))
            assertEquals("""{"state":"OFF"}""", (numStates.last() as StateConverger.Observation.Known).payload)
        } finally {
            numRig.close()
        }

        val onOffController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/status/brightness", on = "1", off = "0"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(onOffController.colorCapable())
        assertFalse(onOffController.brightnessCapable())
        val onOffRig = rig(led = onOffController)
        val onOffStates = CopyOnWriteArrayList<StateConverger.Observation>()
        try {
            onOffRig.core.addStateSink { channel, obs -> if (channel == "led") onOffStates += obs }
            onOffRig.start()
            assertEquals(
                PanelAssistantCommandResult.Applied,
                submitNative(onOffRig, "led", CommandValue.Light(on = true, brightness = 10)),
            )
            assertEquals("1\n", monoFile.readText())
            val json = JSONObject((onOffStates.last() as StateConverger.Observation.Known).payload)
            assertEquals("ON", json.getString("state"))
            assertFalse("monochrome on/off LED must omit brightness: $json", json.has("brightness"))
            assertFalse("monochrome on/off LED must omit color: $json", json.has("color"))
        } finally {
            onOffRig.close()
        }
    }

    @Test fun `stored RGB color replayed on a monochrome LED writes full brightness on start and hold close`() {
        val root = ledRoot()
        val monoFile = ledFile(root, "status")
        val controller = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/status/brightness", max = 255),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        val rig = rig(led = controller)
        val states = CopyOnWriteArrayList<StateConverger.Observation>()
        try {
            rig.config.lastLed = "1,128,32,0,0"
            rig.config.lastLedEffect = ""
            rig.core.addStateSink { channel, obs -> if (channel == "led") states += obs }
            rig.start()

            // Startup replay must write 128 (not 32*128/255 = 16), matching HA's reported brightness.
            assertEquals("128\n", monoFile.readText())
            val json = JSONObject((states.last() as StateConverger.Observation.Known).payload)
            assertEquals("brightness", json.getString("color_mode"))
            assertEquals(128, json.getInt("brightness"))
            assertFalse(json.has("color"))
        } finally {
            rig.close()
        }
    }

    @Test fun `runtime controller refuses non-LED-class paths leaf symlinks escaping directories and missing files`() {
        val root = ledRoot()
        val outsideDir = File(temp.root, "outside").apply { mkdirs() }
        val outsideFile = File(outsideDir, "secret").apply { writeText("keep\n") }

        // 1. Direct non-LED-class path bypassing YAML validator
        val badPathController = SysfsLedController(
            ProfileLedSysfs(node = outsideFile.absolutePath),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(badPathController.available())
        assertEquals(LedBackend.UNAVAILABLE, badPathController.backend())
        assertFalse(badPathController.setRgb(255, 255, 255))
        assertFalse(badPathController.off())
        assertEquals("keep\n", outsideFile.readText())

        // 2. Attribute leaf is a symlink pointing outside
        val leafSymlinkDir = File(root, "sym_leaf").apply { mkdirs() }
        Files.createSymbolicLink(File(leafSymlinkDir, "brightness").toPath(), outsideFile.toPath())
        val leafSymlinkController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/sym_leaf/brightness"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(leafSymlinkController.available())
        assertFalse(leafSymlinkController.setRgb(255, 0, 0))
        assertEquals("keep\n", outsideFile.readText())

        // 3. Device directory is a symlink escaping outside ledClassRoot
        val outsideAttr = File(outsideDir, "brightness").apply { writeText("keep\n") }
        Files.createSymbolicLink(File(root, "escape_dev").toPath(), outsideDir.toPath())
        val escapeDirController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/escape_dev/brightness"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(escapeDirController.available())
        assertFalse(escapeDirController.setRgb(255, 0, 0))
        assertEquals("keep\n", outsideAttr.readText())

        // 4. Target is a directory instead of a regular file
        File(root, "dir_attr/brightness").mkdirs()
        val dirAttrController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/dir_attr/brightness"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(dirAttrController.available())
        assertFalse(dirAttrController.setRgb(255, 0, 0))

        // 5. Missing file is never created
        File(root, "missing_dev").mkdirs()
        val missingController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/missing_dev/brightness"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(missingController.available())
        assertFalse(missingController.setRgb(255, 0, 0))
        assertFalse(File(root, "missing_dev/brightness").exists())

        // 6. Forbidden attribute name directly passed to controller
        ledFile(root, "avs-pwm-led", "avsux_select").writeText("keep\n")
        val forbiddenController = SysfsLedController(
            ProfileLedSysfs(node = "/sys/class/leds/avs-pwm-led/avsux_select"),
            ledClassRoot = root,
            allowRealSysDevices = false,
        )
        assertFalse(forbiddenController.available())
        assertFalse(forbiddenController.setRgb(255, 0, 0))
        assertEquals("keep\n", File(root, "avs-pwm-led/avsux_select").readText())
    }
}
