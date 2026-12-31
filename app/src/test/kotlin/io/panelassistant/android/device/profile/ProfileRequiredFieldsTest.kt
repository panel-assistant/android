package io.panelassistant.android.device.profile

import io.panelassistant.android.audio.MicrophoneCaptureDeclaration
import org.junit.Assert.assertEquals
import org.junit.Test
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.schema.JsonSchema

/** The schema's `required` tells an author what the app will refuse, so it is checked against refusals. */
class ProfileRequiredFieldsTest {
    @Test fun aFieldIsRequiredExactlyWhenItsBlockIsRefusedWithoutIt() {
        val profiles = listOf(plain, full, rgbSysfs).map { it.toYamlMap() }
        profiles.forEach { assertEquals(emptyList<ProfileIssue>(), errors(it)) }

        val fields = ProfileMetadata.schema.fields
        val refused = fields.filter { field ->
            val key = field.path.substringAfterLast('.').removeSuffix("[]")
            val parent = field.path.substringBeforeLast('.', "")
            val refusals = profiles.flatMap { profile ->
                blocks(profile, parent).map { block ->
                    val value = block.remove(key)
                    errors(profile).isNotEmpty().also { if (value != null) block[key] = value }
                }
            }
            check(refusals.isNotEmpty()) { "No profile here has the block holding ${field.path}." }
            // A key another key can stand in for, such as an evdev node or device name, is missing from a valid block.
            refusals.all { it }
        }

        assertEquals(refused.map { it.path }, fields.filter { it.required }.map { it.path })
    }

    /** Every block of the format, with the keys that only a cross-field rule asks for left out. */
    private val plain = testProfileDocument().let { base ->
        base.copy(
            soc = ProfileSoc("Test SoC", cpuCores = listOf(ProfileCpuCoreCluster("Arm Cortex-A55", 4))),
            logging = ProfileLogging(listOf("selinux-permissive")),
            metadata = base.metadata.copy(links = listOf(ProfileLink("Product page", "https://example.org/panel"))),
            requires = ProfileRequirements(drivers = setOf("screen.brightness-zero", "input.evdev", "input.android-keys", "update.webview")),
            platform = base.platform.copy(launcher = ProfileLauncher(vendorService = ProfileVendorService("com.example.vendor/.Main", 8080))),
            hardware = base.hardware.copy(
                microphoneCapture = MicrophoneCaptureDeclaration(),
                backlight = ProfileBacklight(ProfileLightCurve()),
            ),
            sensors = ProfileSensors(proximityCalibration = ProfileProximityCalibration(1, "ranged", 0f, 100f, "Bench measurement.")),
            input = ProfileInput(
                evdevButtons = listOf(
                    ProfileEvdevButton("/dev/input/event1", 100, grab = false, eventType = "KEYCODE_F1"),
                    ProfileEvdevButton("", 101, grab = false, eventType = "KEYCODE_F2", deviceName = "gpio-keys"),
                ),
                proximityKeys = ProfileProximityKeys("proximity-keys", 200, 201),
            ),
            display = ProfileDisplay(
                geometry = listOf(
                    ProfileDisplayGeometry(widthPx = 480, heightPx = 480, activeDiagonalIn = 4f, evidence = DisplayGeometryEvidence.MODULE),
                    ProfileDisplayGeometry(widthPx = 1280, heightPx = 800, activeWidthMm = 217f, activeHeightMm = 136f, evidence = DisplayGeometryEvidence.MODULE),
                ),
            ),
            provisioning = ProfileProvisioning(
                software = ProfileProvisioningSoftware(
                    webView = ProfileWebViewProvisioning(
                        abis = listOf("arm64-v8a"),
                        maxMajor = 138,
                        launchOptions = ProfileWebViewLaunchOptions(
                            gpuMemoryMb = 128,
                            gpuProgramCacheKb = 16384,
                        ),
                    ),
                    companion = ProfileCompanionProvisioning("2026.1.1"),
                ),
                packages = listOf(ProfilePackageIntent("com.example.vendor", ProfilePackageDesiredState.DISABLED, ProfileProvisioningImportance.OPTIONAL)),
                recipes = listOf(ProfileRecipeSelection(ProfileMetadata.recipes.first())),
            ),
        )
    }

    /** Blocks that are only valid beside another key. */
    private val full = plain.copy(
        requires = plain.requires.copy(drivers = plain.requires.drivers + setOf("input.button-backlight", "led.sysfs", "relay.sysfs")),
        hardware = plain.hardware.copy(
            led = ProfileLed("sysfs", sysfs = ProfileLedSysfs(node = "/sys/class/leds/status/brightness")),
            hasButtonBacklight = true,
            buttonBacklight = ProfileLightCurve(),
            relayBase = "/sys/class/strelay",
            relayCount = 1,
        ),
        sensors = ProfileSensors(
            proximityCalibration = plain.sensors.proximityCalibration!!.copy(formatVersion = 2, wave = ProfileWaveCalibration("single", 0f, 100f)),
        ),
        input = plain.input.copy(
            relayInputs = listOf(ProfileRelayInput("relay detect", 87, 1)),
        ),
    )

    /** RGB variant of `hardware.led.sysfs`, proving neither `node` nor `red`/`green`/`blue` is individually required. */
    private val rgbSysfs = plain.copy(
        requires = plain.requires.copy(drivers = plain.requires.drivers + "led.sysfs"),
        hardware = plain.hardware.copy(
            led = ProfileLed(
                "sysfs",
                sysfs = ProfileLedSysfs(
                    red = "/sys/class/leds/led_r/brightness",
                    green = "/sys/class/leds/led_g/brightness",
                    blue = "/sys/class/leds/led_b/brightness",
                ),
            ),
        ),
    )

    private val dump = Dump(DumpSettings.builder().setSchema(JsonSchema()).build())

    private fun errors(profile: Map<String, Any>): List<ProfileIssue> {
        val parsed = ProfileYaml.parse(dump.dumpToString(profile))
        val issues = parsed.issues + parsed.document?.let { ProfileValidator.validate(it, "1.0.0", bundled = false) }.orEmpty()
        return issues.filter { it.severity == ProfileIssueSeverity.ERROR }
    }

    /** Every mapping at [path], where `[]` steps into each item of a list. */
    @Suppress("UNCHECKED_CAST")
    private fun blocks(root: Map<String, Any>, path: String): List<MutableMap<String, Any>> =
        path.split('.').filter { it.isNotEmpty() }.fold(listOf(root)) { parents, step ->
            parents.mapNotNull { it[step.removeSuffix("[]")] }
                .flatMap { if (step.endsWith("[]")) it as List<Map<String, Any>> else listOf(it as Map<String, Any>) }
        } as List<MutableMap<String, Any>>
}
