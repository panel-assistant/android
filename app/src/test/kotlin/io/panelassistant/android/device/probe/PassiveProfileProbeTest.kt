package io.panelassistant.android.device.probe

import io.panelassistant.android.device.profile.DeviceFacts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PassiveProfileProbeTest {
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
}
