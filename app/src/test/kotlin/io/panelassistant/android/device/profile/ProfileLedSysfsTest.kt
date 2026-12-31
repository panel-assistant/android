package io.panelassistant.android.device.profile

import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.hardware.LedFactory
import io.panelassistant.android.hardware.LedSysfsPath
import io.panelassistant.android.hardware.SysfsLedController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileLedSysfsTest {
    @Test fun `valid RGB and monochrome LED-class profiles round-trip and stay unprivileged`() {
        val cases = listOf(
            // Standard RGB numeric
            ProfileLed(
                mechanism = "sysfs",
                transfer = "gamma",
                gamma = 2.2,
                sysfs = ProfileLedSysfs(
                    red = "/sys/class/leds/led_r/brightness",
                    green = "/sys/class/leds/led_g/brightness",
                    blue = "/sys/class/leds/led_b/brightness",
                    max = 100,
                ),
            ),
            // Swapped RGB channels with on/off tokens and no brightness
            ProfileLed(
                mechanism = "sysfs",
                sysfs = ProfileLedSysfs(
                    red = "/sys/class/leds/led_green/brightness",
                    green = "/sys/class/leds/led_red/brightness",
                    blue = "/sys/class/leds/led_blue/brightness",
                    on = "o",
                    off = "c",
                ),
            ),
            // Monochrome numeric with colon-named Linux LED class device
            ProfileLed(
                mechanism = "sysfs",
                sysfs = ProfileLedSysfs(
                    node = "/sys/class/leds/rgb:status-0.1/brightness",
                ),
            ),
            // Monochrome on/off
            ProfileLed(
                mechanism = "sysfs",
                sysfs = ProfileLedSysfs(
                    node = "/sys/class/leds/status/brightness",
                    on = "1",
                    off = "0",
                ),
            ),
        )

        for (led in cases) {
            val raw = yaml(led)
            val parsed = ProfileYaml.parse(raw)
            assertTrue("parse issues for $led: ${parsed.issues}", parsed.issues.isEmpty())
            val document = requireNotNull(parsed.document)
            val issues = ProfileValidator.validate(document, "1.1.0", bundled = false)
            assertTrue("validation issues for $led: $issues", issues.isEmpty())
            val risks = ProfileValidator.risks(document, overridesBundled = false)
            assertFalse("led.sysfs must not add ROOT_PATHS: $risks", ProfileRisk.ROOT_PATHS in risks)
            assertFalse("led.sysfs must not add RELAY_OR_GPIO_WRITES: $risks", ProfileRisk.RELAY_OR_GPIO_WRITES in risks)
            val profile = DataDeviceProfile(document, "", ProfileYaml.sha256(raw), trustedBundledContent = false)
            assertEquals(LedMechanism.SYSFS, profile.ledMechanism)
            assertEquals(led.sysfs, profile.ledSysfs)
            assertEquals(ProfileHelperAuthorityDemand.NONE, ProfileMetadata.helperAuthorityDemand["led.sysfs"])
            assertTrue(LedFactory.detect(profile) is SysfsLedController)
        }

        // On a profile that does not otherwise need the helper, led.sysfs does not trigger usesDaemon.
        val suDoc = testProfileDocument().copy(
            platform = ProfilePlatform(suForm = "android", appCanSu = true),
            requires = ProfileRequirements(drivers = setOf("access.android-su", "screen.brightness-zero", "led.sysfs")),
            hardware = ProfileHardware(
                ProfileLed("sysfs", sysfs = ProfileLedSysfs(node = "/sys/class/leds/status/brightness")),
                "brightness-zero",
            ),
        )
        assertTrue(ProfileValidator.validate(suDoc, "1.1.0", bundled = false).isEmpty())
        assertFalse(DataDeviceProfile(suDoc, "", "rev", trustedBundledContent = false).usesDaemon)
    }

    @Test fun `every path outside the LED class is refused`() {
        val nonLedClassPaths = listOf(
            "",
            "leds/red/brightness",
            "/sys/class/adw/adwdev/adwred",
            "/sys/class/leds_ctrl/leds",
            "/sys/devices/platform/leds/red_enable",
            "/sys/class/backlight/backlight/brightness",
            "/sys/class/relay/relay1/value",
            "/sys/class/gpio/export",
            "/sys/class/gpio/gpio120/value",
            "/dev/ledjni",
            "/dev/ws2812_pwm",
            "/proc/vendor/led_ctrl",
            "/data/local/tmp/led",
            "/sys/class/leds",
            "/sys/class/leds/",
            "/sys/class/leds/red",
            "/sys/class/leds/red/power/control",
            "/sys/class/leds/red/device/brightness",
            "/sys/class/leds/red/sub/brightness",
        )
        for (bad in nonLedClassPaths) {
            assertPathRefused(bad, "node")
            assertPathRefused(bad, "red")
            assertPathRefused(bad, "green")
            assertPathRefused(bad, "blue")
        }
    }

    @Test fun `every path traversal and malformed segment is refused`() {
        val malformedPaths = listOf(
            "/sys/class/leds/../backlight/brightness",
            "/sys/class/leds/red/../../gpio/export",
            "/sys/class/leds/./red/brightness",
            "/sys/class/leds/red/.",
            "/sys/class/leds/red/..",
            "/sys/class/leds//red/brightness",
            "/sys/class/leds/red//brightness",
            "/sys/class/leds/red/brightness/",
            "/sys/class/leds/red\\brightness",
            "/sys/class/leds/.hidden/brightness",
            "/sys/class/leds/-dash/brightness",
            "/sys/class/leds/red/.brightness",
            "/sys/class/leds/red/-brightness",
            "/sys/class/leds/red /brightness",
            "/sys/class/leds/red/brightness ",
            "/sys/class/leds/red/brightness\n",
            "/sys/class/leds/red/brightness\t",
            "/sys/class/leds/${"a".repeat(65)}/brightness",
            "/sys/class/leds/red/${"b".repeat(65)}",
        )
        for (bad in malformedPaths) {
            assertPathRefused(bad, "node")
        }
    }

    @Test fun `every forbidden kernel metadata and firmware hazard attribute is refused`() {
        val forbidden = LedSysfsPath.FORBIDDEN_ATTRIBUTES + setOf("UEVENT", "AVSUX_SELECT", "Custom_Animation", "Trigger")
        for (attr in forbidden) {
            assertPathRefused("/sys/class/leds/avs-pwm-led/$attr", "node")
        }
    }

    @Test fun `incomplete conflicting or duplicate channel layouts are refused`() {
        val badConfigs = listOf(
            // Empty sysfs block
            ProfileLedSysfs(),
            // Both node and RGB
            ProfileLedSysfs(
                node = "/sys/class/leds/status/brightness",
                red = "/sys/class/leds/r/brightness",
                green = "/sys/class/leds/g/brightness",
                blue = "/sys/class/leds/b/brightness",
            ),
            // Both node and one RGB channel
            ProfileLedSysfs(
                node = "/sys/class/leds/status/brightness",
                red = "/sys/class/leds/r/brightness",
            ),
            // Partial RGB sets
            ProfileLedSysfs(red = "/sys/class/leds/r/brightness"),
            ProfileLedSysfs(red = "/sys/class/leds/r/brightness", green = "/sys/class/leds/g/brightness"),
            ProfileLedSysfs(red = "/sys/class/leds/r/brightness", blue = "/sys/class/leds/b/brightness"),
            ProfileLedSysfs(green = "/sys/class/leds/g/brightness", blue = "/sys/class/leds/b/brightness"),
            // Duplicate RGB paths
            ProfileLedSysfs(
                red = "/sys/class/leds/r/brightness",
                green = "/sys/class/leds/r/brightness",
                blue = "/sys/class/leds/b/brightness",
            ),
            ProfileLedSysfs(
                red = "/sys/class/leds/r/brightness",
                green = "/sys/class/leds/g/brightness",
                blue = "/sys/class/leds/r/brightness",
            ),
            ProfileLedSysfs(
                red = "/sys/class/leds/r/brightness",
                green = "/sys/class/leds/g/brightness",
                blue = "/sys/class/leds/g/brightness",
            ),
        )
        for (sysfs in badConfigs) {
            val issues = validateLed(ProfileLed(mechanism = "sysfs", sysfs = sysfs))
            assertTrue("expected error for $sysfs, got $issues", issues.any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs"
            })
        }
    }

    @Test fun `invalid on-off tokens max bounds and transfer combinations are refused`() {
        val validNode = "/sys/class/leds/status/brightness"
        val invalid = listOf(
            "hardware.led.sysfs" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "o")),
            "hardware.led.sysfs" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, off = "c")),
            "hardware.led.sysfs" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "o", off = "o")),
            "hardware.led.sysfs.on" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "", off = "c")),
            "hardware.led.sysfs.on" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "o n", off = "c")),
            "hardware.led.sysfs.off" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "o", off = "x".repeat(17))),
            "hardware.led.sysfs.max" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, on = "o", off = "c", max = 255)),
            "hardware.led.sysfs.max" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, max = 0)),
            "hardware.led.sysfs.max" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, max = -5)),
            "hardware.led.sysfs.max" to ProfileLed(mechanism = "sysfs", sysfs = ProfileLedSysfs(node = validNode, max = 65536)),
            "hardware.led.transfer" to ProfileLed(mechanism = "sysfs", transfer = "gamma", gamma = 2.2, sysfs = ProfileLedSysfs(node = validNode, on = "o", off = "c")),
            "hardware.led.transfer" to ProfileLed(mechanism = "sysfs", transfer = "perceptual", sysfs = ProfileLedSysfs(node = validNode, on = "o", off = "c")),
            "hardware.led.transfer" to ProfileLed(mechanism = "sysfs", transfer = "rk3576-four-bit", sysfs = ProfileLedSysfs(node = validNode)),
            "hardware.led.count" to ProfileLed(mechanism = "sysfs", count = 10, sysfs = ProfileLedSysfs(node = validNode)),
        )
        for ((expectedPath, led) in invalid) {
            val issues = validateLed(led)
            assertTrue("expected $expectedPath error for $led, got $issues", issues.any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == expectedPath
            })
        }
    }

    @Test fun `mechanism and driver mismatches with hardware led sysfs are refused`() {
        // mechanism: sysfs without sysfs block
        val missingSysfs = validateLed(ProfileLed(mechanism = "sysfs"))
        assertTrue(missingSysfs.toString(), missingSysfs.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs"
        })

        // sysfs block on every non-sysfs mechanism is refused
        val validSysfs = ProfileLedSysfs(node = "/sys/class/leds/status/brightness")
        for (other in listOf("none", "autodetect", "rk3576-ioctl", "rk3576-ioctl-daemon")) {
            val issues = validateLed(ProfileLed(mechanism = other, sysfs = validSysfs))
            assertTrue("expected refusal on $other, got $issues", issues.any {
                it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs"
            })
        }

        // sysfs-daemon accepts both legacy (no sysfs block) and profile-described /sys/class/leds/ nodes,
        // while enforcing the exact same LED-class, transfer, and sandbox rules.
        val daemonRgb = ProfileLed(
            mechanism = "sysfs-daemon",
            sysfs = ProfileLedSysfs(
                red = "/sys/class/leds/led_r/brightness",
                green = "/sys/class/leds/led_g/brightness",
                blue = "/sys/class/leds/led_b/brightness",
                on = "o",
                off = "c",
            ),
        )
        val daemonMono = ProfileLed(
            mechanism = "sysfs-daemon",
            sysfs = ProfileLedSysfs(node = "/sys/class/leds/status/brightness", max = 100),
        )
        val daemonLegacy = ProfileLed(mechanism = "sysfs-daemon")
        for (led in listOf(daemonRgb, daemonMono, daemonLegacy)) {
            val raw = yaml(led)
            val parsed = ProfileYaml.parse(raw)
            assertTrue("parse issues for $led: ${parsed.issues}", parsed.issues.isEmpty())
            val document = requireNotNull(parsed.document)
            val issues = ProfileValidator.validate(document, "1.1.0", bundled = false)
            assertTrue("validation issues for $led: $issues", issues.isEmpty())
            val profile = DataDeviceProfile(document, "", ProfileYaml.sha256(raw), trustedBundledContent = false)
            assertEquals(LedMechanism.SYSFS_DAEMON, profile.ledMechanism)
            assertEquals(led.sysfs, profile.ledSysfs)
            val detected = LedFactory.detect(profile)
            assertTrue(detected is io.panelassistant.android.hardware.SocketLedController)
            assertEquals(led.sysfs?.node == null, detected.colorCapable())
            assertEquals(led.sysfs?.on == null, detected.brightnessCapable())
        }

        // sysfs-daemon refuses non-LED-class paths, forbidden attrs, rk3576-four-bit, and app_can_su: true.
        val badDaemonPath = validateLed(
            ProfileLed(mechanism = "sysfs-daemon", sysfs = ProfileLedSysfs(node = "/sys/class/adw/adwdev/adwred")),
        )
        assertTrue(badDaemonPath.toString(), badDaemonPath.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs.node"
        })
        val badDaemonHazard = validateLed(
            ProfileLed(mechanism = "sysfs-daemon", sysfs = ProfileLedSysfs(node = "/sys/class/leds/avs-pwm-led/avsux_select")),
        )
        assertTrue(badDaemonHazard.toString(), badDaemonHazard.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs.node"
        })
        val badDaemonStub = validateLed(
            ProfileLed(mechanism = "sysfs-daemon", transfer = "rk3576-four-bit", sysfs = validSysfs),
        )
        assertTrue(badDaemonStub.toString(), badDaemonStub.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.transfer"
        })
        val suDaemonDoc = testProfileDocument().copy(
            platform = ProfilePlatform(suForm = "android", appCanSu = true),
            requires = ProfileRequirements(drivers = setOf("access.android-su", "screen.brightness-zero", "led.sysfs-daemon")),
            hardware = ProfileHardware(daemonMono, "brightness-zero"),
        )
        val suDaemonIssues = ProfileValidator.validate(suDaemonDoc, "1.1.0", bundled = false)
        assertTrue(suDaemonIssues.toString(), suDaemonIssues.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.mechanism"
        })

        // Missing led.sysfs driver
        val base = testProfileDocument()
        val missingDriver = base.copy(
            hardware = base.hardware.copy(led = ProfileLed(mechanism = "sysfs", sysfs = validSysfs)),
        )
        val driverIssues = ProfileValidator.validate(missingDriver, "1.1.0", bundled = false)
        assertTrue(driverIssues.toString(), driverIssues.any {
            it.severity == ProfileIssueSeverity.ERROR &&
                it.path == "requires.drivers" &&
                it.presentation?.params?.get("value") == "led.sysfs"
        })
    }

    private fun assertPathRefused(badPath: String, field: String) {
        val sysfs = when (field) {
            "node" -> ProfileLedSysfs(node = badPath)
            "red" -> ProfileLedSysfs(red = badPath, green = "/sys/class/leds/g/brightness", blue = "/sys/class/leds/b/brightness")
            "green" -> ProfileLedSysfs(red = "/sys/class/leds/r/brightness", green = badPath, blue = "/sys/class/leds/b/brightness")
            "blue" -> ProfileLedSysfs(red = "/sys/class/leds/r/brightness", green = "/sys/class/leds/g/brightness", blue = badPath)
            else -> error("unexpected field $field")
        }
        val issues = validateLed(ProfileLed(mechanism = "sysfs", sysfs = sysfs))
        assertTrue("expected refusal for $field='$badPath', got $issues", issues.any {
            it.severity == ProfileIssueSeverity.ERROR && it.path == "hardware.led.sysfs.$field"
        })
    }

    private fun validateLed(led: ProfileLed): List<ProfileIssue> {
        val raw = yaml(led)
        val parsed = ProfileYaml.parse(raw)
        return parsed.issues + parsed.document?.let {
            ProfileValidator.validate(it, "1.1.0", bundled = false)
        }.orEmpty()
    }

    private fun yaml(led: ProfileLed): String {
        val baseline = testProfileDocument()
        return ProfileYaml.serialize(
            baseline.copy(
                hardware = baseline.hardware.copy(led = led),
                requires = baseline.requires.copy(
                    drivers = baseline.requires.drivers + setOf("led.${led.mechanism}").filterNot { led.mechanism == "none" },
                ),
            ),
        )
    }
}
