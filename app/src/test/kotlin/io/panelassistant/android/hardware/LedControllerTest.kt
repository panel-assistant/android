package io.panelassistant.android.hardware

import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.device.profile.ProfileLedSysfs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LedControllerTest {
    @Test fun socketBackendRequiresExactOperationAcknowledgement() {
        val daemon = FakeDaemon(mapOf("LEDPROBE" to "sysfs", "RGB 0 128 255" to "OK", "OFF" to "ERR"))
        val led = SocketLedController(daemon)

        assertTrue(led.available())
        assertTrue(led.setRgb(-1, 128, 999))
        assertFalse(led.off())
        assertEquals(listOf("LEDPROBE", "RGB 0 128 255", "OFF"), daemon.sent)
    }

    @Test fun socketBackendAppliesTheProfileTransfer() {
        val daemon = FakeDaemon(mapOf("RGB 56 0 255" to "OK"))
        assertTrue(SocketLedController(daemon, LedTransfer.curved(TransferCurve.Gamma(2.2))).setRgb(128, 0, 255))
        assertEquals(listOf("RGB 56 0 255"), daemon.sent)
    }

    @Test fun socketProfileSysfsDrivesRgbNumericAndSwappedOnOffThroughLedVerbs() {
        val numericConfig = ProfileLedSysfs(
            red = "/sys/class/leds/led_r/brightness",
            green = "/sys/class/leds/led_g/brightness",
            blue = "/sys/class/leds/led_b/brightness",
            max = 100,
        )
        val gamma = TransferCurve.Gamma(2.2)
        val expectedMid = SysfsLedController.scaleNumeric(gamma.toHardware(128), 100)
        val numericDaemon = FakeDaemon(
            mapOf(
                "LEDCHECK /sys/class/leds/led_r/brightness" to "OK",
                "LEDCHECK /sys/class/leds/led_g/brightness" to "OK",
                "LEDCHECK /sys/class/leds/led_b/brightness" to "OK",
                "LED /sys/class/leds/led_r/brightness 100" to "OK",
                "LED /sys/class/leds/led_g/brightness $expectedMid" to "OK",
                "LED /sys/class/leds/led_b/brightness 0" to "OK",
                "LED /sys/class/leds/led_r/brightness 0" to "OK",
                "LED /sys/class/leds/led_g/brightness 0" to "OK",
            ),
        )
        val numericLed = SocketLedController(numericDaemon, LedTransfer.curved(gamma), numericConfig)
        assertTrue(numericLed.colorCapable())
        assertTrue(numericLed.brightnessCapable())
        assertEquals(LedBackend.HELPER_SYSFS, numericLed.backend())
        assertTrue(numericLed.available())
        assertFalse(numericLed.confirmedAbsent)
        assertTrue(numericLed.setRgb(255, 128, 0))
        assertTrue(numericLed.off())
        assertEquals(
            listOf(
                "LEDCHECK /sys/class/leds/led_r/brightness",
                "LEDCHECK /sys/class/leds/led_g/brightness",
                "LEDCHECK /sys/class/leds/led_b/brightness",
                "LEDCHECK /sys/class/leds/led_r/brightness",
                "LEDCHECK /sys/class/leds/led_g/brightness",
                "LEDCHECK /sys/class/leds/led_b/brightness",
                "LED /sys/class/leds/led_r/brightness 100",
                "LED /sys/class/leds/led_g/brightness $expectedMid",
                "LED /sys/class/leds/led_b/brightness 0",
                "LED /sys/class/leds/led_r/brightness 0",
                "LED /sys/class/leds/led_g/brightness 0",
                "LED /sys/class/leds/led_b/brightness 0",
            ),
            numericDaemon.sent,
        )

        val onOffConfig = ProfileLedSysfs(
            red = "/sys/class/leds/led_green/brightness",
            green = "/sys/class/leds/led_red/brightness",
            blue = "/sys/class/leds/led_blue/brightness",
            on = "o",
            off = "c",
        )
        val onOffDaemon = FakeDaemon(
            mapOf(
                "LEDCHECK /sys/class/leds/led_green/brightness" to "OK",
                "LEDCHECK /sys/class/leds/led_red/brightness" to "OK",
                "LEDCHECK /sys/class/leds/led_blue/brightness" to "OK",
                "LED /sys/class/leds/led_green/brightness o" to "OK",
                "LED /sys/class/leds/led_red/brightness c" to "OK",
                "LED /sys/class/leds/led_blue/brightness c" to "OK",
                "LED /sys/class/leds/led_green/brightness c" to "OK",
            ),
        )
        val onOffLed = SocketLedController(onOffDaemon, sysfs = onOffConfig)
        assertTrue(onOffLed.colorCapable())
        assertFalse(onOffLed.brightnessCapable())
        assertEquals(LedBackend.HELPER_SYSFS, onOffLed.backend())
        assertTrue(onOffLed.setRgb(255, 0, 0))
        assertTrue(onOffLed.off())
    }

    @Test fun socketProfileSysfsDrivesMonochromeAndDistinguishesOldHelperFromConfirmedAbsence() {
        val monoConfig = ProfileLedSysfs(node = "/sys/class/leds/status/brightness", max = 255)

        // Old helper (< 1.26) replies ERR to LEDCHECK -> UNAVAILABLE (not confirmedAbsent), so upgrading recovers.
        val replies = mutableMapOf(
            "LEDCHECK /sys/class/leds/status/brightness" to "ERR",
            "VERSION" to "HELPER version=1.25.0 proto=1.25",
        )
        val upgradingDaemon = FakeDaemon(replies)
        val led = SocketLedController(upgradingDaemon, sysfs = monoConfig)
        assertFalse(led.colorCapable())
        assertTrue(led.brightnessCapable())
        assertEquals(LedBackend.UNAVAILABLE, led.backend())
        assertFalse(led.confirmedAbsent)

        replies["LEDCHECK /sys/class/leds/status/brightness"] = "OK"
        replies["LED /sys/class/leds/status/brightness 128"] = "OK"
        replies["LED /sys/class/leds/status/brightness 0"] = "OK"
        assertEquals(LedBackend.HELPER_SYSFS, led.backend())
        assertTrue(led.setRgb(128, 32, 0))
        assertTrue(led.off())

        // Protocol 1.26+ helper replying ERR to LEDCHECK proves the node is absent.
        val absentDaemon = FakeDaemon(
            mapOf(
                "LEDCHECK /sys/class/leds/status/brightness" to "ERR",
                "VERSION" to "HELPER version=1.26.0 proto=1.26",
            ),
        )
        val absentLed = SocketLedController(absentDaemon, sysfs = monoConfig)
        assertEquals(LedBackend.ABSENT, absentLed.backend())
        assertTrue(absentLed.confirmedAbsent)
        assertFalse(absentLed.available())
    }

    @Test fun socketProfileSysfsRefusesNonLedClassAndForbiddenPathsBeforeContactingHelper() {
        for (badPath in listOf(
            "/sys/class/adw/adwdev/adwred",
            "/sys/class/leds/avs-pwm-led/avsux_select",
            "/sys/class/leds/../backlight/brightness",
        )) {
            val daemon = FakeDaemon(emptyMap())
            val led = SocketLedController(daemon, sysfs = ProfileLedSysfs(node = badPath))
            assertEquals(LedBackend.ABSENT, led.backend())
            assertTrue(led.confirmedAbsent)
            assertFalse(led.available())
            assertFalse(led.setRgb(255, 255, 255))
            assertFalse(led.off())
            assertEquals("must never send invalid path $badPath to helper", emptyList<String>(), daemon.sent)
        }
    }

    @Test fun ioctlFallbackKeepsADeclaredCurveAndDropsOnlyTheStub() {
        val curve = LedTransfer.curved(TransferCurve.Gamma(2.2))
        val levels = listOf(-1, 0, 64, 128, 255, 999)
        assertEquals(listOf(0, 0, 12, 56, 255, 255), levels.map(LedFactory.fallbackTransfer(curve)::toHardware))
        for (transfer in listOf(LedTransfer.Rk3576FourBit, LedTransfer.Identity)) {
            assertEquals(listOf(0, 0, 64, 128, 255, 255), levels.map(LedFactory.fallbackTransfer(transfer)::toHardware))
        }
    }

    @Test fun theIdentityCurveIsThePassthrough() {
        val transfer = LedTransfer.curved(TransferCurve.Identity)
        assertEquals(listOf(0, 0, 128, 255, 255), listOf(-1, 0, 128, 255, 999).map(transfer::toHardware))
    }

    @Test fun socketProbeDistinguishesAbsentAndLegacyHelpers() {
        assertFalse(SocketLedController(FakeDaemon(mapOf("LEDPROBE" to "none"))).available())
        assertTrue(SocketLedController(FakeDaemon(mapOf("LEDPROBE" to "ERR"), available = true)).available())
        assertFalse(SocketLedController(FakeDaemon(mapOf("LEDPROBE" to "ERR"), available = false)).available())
    }

    @Test fun nativeBackendPropagatesResultsAndAppliesTransfer() {
        val driver = FakeNativeDriver()
        val led = Rk3576LedController(LedTransfer.Rk3576FourBit, driver)

        assertTrue(led.available())
        assertTrue(led.setRgb(255, 128, -1))
        assertEquals(Triple(15, 7, 0), driver.lastRgb)
        driver.rgbResult = -5
        driver.offResult = -6
        assertFalse(led.setRgb(1, 2, 3))
        assertFalse(led.off())
    }

    @Test fun everyProfileTransferWritesTheSameBytesOnEachChannel() {
        val gamma = TransferCurve.Gamma(2.2)
        val points = TransferCurve.Points(listOf(0 to 0, 128 to 32, 255 to 255))
        val expected = mapOf<LedTransfer, (Int) -> Int>(
            LedTransfer.Identity to { it },
            LedTransfer.Rk3576FourBit to { it * 15 / 255 },
            LedTransfer.curved(gamma) to { gamma.toHardware(it) },
            LedTransfer.curved(points) to { points.toHardware(it) },
        )
        for ((transfer, bytes) in expected) {
            val driver = FakeNativeDriver()
            val led = Rk3576LedController(transfer, driver)
            for (v in 0..255) {
                assertTrue(led.setRgb(v, 255 - v, v))
                assertEquals("$transfer at $v", Triple(bytes(v), bytes(255 - v), bytes(v)), driver.lastRgb)
            }
        }
    }

    private class FakeNativeDriver : LedNativeDriver {
        var lastRgb: Triple<Int, Int, Int>? = null
        var rgbResult = 0
        var offResult = 0
        override fun available() = true
        override fun setRgb(r: Int, g: Int, b: Int): Int { lastRgb = Triple(r, g, b); return rgbResult }
        override fun off() = offResult
    }
}
