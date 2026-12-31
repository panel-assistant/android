package io.panelassistant.android.device.probe

import io.panelassistant.android.device.profile.DeviceFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class PassiveProfileProbeTest {
    @get:Rule val temp = TemporaryFolder()
    @Test
    fun `report contains only bounded passive observations`() {
        val report = PassiveProfileReportFactory.create(
            PassiveProbeSnapshot(
                generatedAtEpochMs = 123L,
                facts = DeviceFacts("Panel X", "board_x", "fw_1.2.3"),
                androidSdk = 30,
                abis = listOf("arm64-v8a"),
                board = "rk-board",
                hardware = "rockchip",
                widthPx = 1280,
                heightPx = 800,
                densityDpi = 240,
                sensors = setOf(PassiveSensor.LIGHT, PassiveSensor.PROXIMITY),
                ledJniReadable = false,
                ws2812PwmReadable = true,
                sysfsRgbReadable = false,
                sysfsLedNodes = listOf("led_b:brightness(rw)", "led_g:brightness(rw)", "led_r:brightness(rw)"),
                cpuGovernors = listOf("schedutil", "performance"),
            ),
        )

        assertEquals(123L, report.generatedAtEpochMs)
        assertEquals("Panel X", report.facts.model)
        assertEquals("true", report.observations.single { it.path == "sensors.light_technology" }.value)
        assertEquals("false", report.observations.single { it.path == "evidence.sensors.temperature" }.value)
        val ledEvidence = report.observations.filter { it.path.startsWith("evidence.led.") }.associate { it.path to it.value }
        assertEquals(
            mapOf(
                "evidence.led.dev_ledjni_readable" to "false",
                "evidence.led.dev_ws2812_pwm_readable" to "true",
                "evidence.led.sysfs_rgb_readable" to "false",
                "evidence.led.sysfs_nodes" to "led_b:brightness(rw),led_g:brightness(rw),led_r:brightness(rw)",
            ),
            ledEvidence,
        )
        assertEquals(
            "schedutil,performance",
            report.observations.single { it.path == "evidence.cpu.available_governors" }.value,
        )
        assertEquals("", report.observations.single { it.path == "match.any[].all[].field = lineage_device" }.value)
        assertEquals("ro.lineage.device", report.observations.single { it.path == "match.any[].all[].field = lineage_device" }.source)
        assertEquals("", report.observations.single { it.path == "match.any[].all[].field = system_device" }.value)
        assertEquals("ro.product.system.device", report.observations.single { it.path == "match.any[].all[].field = system_device" }.source)
        assertEquals("", report.observations.single { it.path == "match.any[].all[].field = oem_product_brand" }.value)
        assertEquals("ro.oem.product.brand", report.observations.single { it.path == "match.any[].all[].field = oem_product_brand" }.source)
        assertTrue(report.observations.all { it.source.isNotBlank() })
    }

    @Test
    fun `passive device facts read and report lineage and system device properties`() {
        val props = mapOf(
            "ro.product.version" to "",
            "ro.lineage.device" to "starfire",
            "ro.product.system.device" to "cronos",
            "ro.oem.product.brand" to "JBL",
        )
        val facts = readPassiveDeviceFacts(
            model = "Lenovo StarView",
            device = "starfire",
            buildDisplay = "lineage_starfire-userdebug 8.1.0",
            systemProp = { key -> props[key].orEmpty() },
        )
        val report = PassiveProfileReportFactory.create(
            PassiveProbeSnapshot(
                generatedAtEpochMs = 456L,
                facts = facts,
                androidSdk = 27,
                abis = listOf("armeabi-v7a"),
                board = "msm8953",
                hardware = "qcom",
                widthPx = 1280,
                heightPx = 800,
                densityDpi = 260,
                sensors = emptySet(),
                ledJniReadable = false,
                ws2812PwmReadable = false,
                sysfsRgbReadable = false,
                cpuGovernors = emptyList(),
            ),
        )

        assertEquals("starfire", report.facts.lineageDevice)
        assertEquals("cronos", report.facts.systemDevice)
        assertEquals("JBL", report.facts.oemProductBrand)
        assertEquals("starfire", report.observations.single { it.path == "match.any[].all[].field = lineage_device" }.value)
        assertEquals("cronos", report.observations.single { it.path == "match.any[].all[].field = system_device" }.value)
        assertEquals("JBL", report.observations.single { it.path == "match.any[].all[].field = oem_product_brand" }.value)
    }

    @Test
    fun `sysfs LED probe lists arbitrary LED class names classifies permissions skips unsafe entries and bounds count`() {
        val ledsDir = File(temp.root, "leds").apply { mkdirs() }
        // Regular LEDs with brightness files
        val ledR = File(ledsDir, "led_r").apply { mkdirs() }
        val ledRBrightness = File(ledR, "brightness").apply { writeText("0\n") }
        val ledG = File(ledsDir, "led_g").apply { mkdirs() }
        val ledGBrightness = File(ledG, "brightness").apply { writeText("0\n") }
        val status = File(ledsDir, "rgb:status").apply { mkdirs() }
        val statusBrightness = File(status, "brightness").apply { writeText("0\n") }
        // Non-brightness LED directory (e.g. avs-pwm-led with avsux_animation only)
        File(ledsDir, "avs-pwm-led").apply { mkdirs() }.let { File(it, "avsux_animation").writeText("0:000000\n") }
        // Symlink brightness leaf must not be classified as a regular brightness file
        val outside = File(temp.root, "outside").apply { writeText("0\n") }
        val symLed = File(ledsDir, "sym_led").apply { mkdirs() }
        Files.createSymbolicLink(File(symLed, "brightness").toPath(), outside.toPath())
        // Malformed / hidden / non-directory entries must be ignored
        File(ledsDir, ".hidden").mkdirs()
        File(ledsDir, "bad name").mkdirs()
        File(ledsDir, "stray_file").writeText("ignored")

        val probed = AndroidPassiveProfileProbe.probeSysfsLedNodes(
            ledClassDir = ledsDir,
            canRead = { it != statusBrightness },
            canWrite = { it == ledRBrightness },
        )

        assertEquals(
            listOf(
                "avs-pwm-led",
                "led_g:brightness(ro)",
                "led_r:brightness(rw)",
                "rgb:status:brightness(restricted)",
                "sym_led",
            ),
            probed,
        )
        assertEquals(emptyList<String>(), AndroidPassiveProfileProbe.probeSysfsLedNodes(File(temp.root, "missing")))

        // Bound check: more than MAX_SYSFS_LED_NODES entries are deterministically capped
        val manyDir = File(temp.root, "many-leds").apply { mkdirs() }
        for (i in 1..40) File(manyDir, "led_%02d".format(i)).mkdirs()
        val capped = AndroidPassiveProfileProbe.probeSysfsLedNodes(manyDir)
        assertEquals(AndroidPassiveProfileProbe.MAX_SYSFS_LED_NODES, capped.size)
        assertEquals("led_01", capped.first())
        assertEquals("led_32", capped.last())
    }
}
