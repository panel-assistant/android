package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.control.FakeBacklight
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.control.FakeWakeTap
import io.panelassistant.android.control.ScreenController
import io.panelassistant.android.control.SleepOutcome
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.LocalWake
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * End-to-end caller tests for the ThinkSmart View (LineageOS 15.1) and Amazon Echo Show / Spot
 * (LineageOS 18.1) community-tier profiles through RuntimeProfileRegistry, ScreenController and
 * ProfileValidator.
 */
class CommunityTierProfilesTest {
    private val thinkSmart get() = BundledProfileFixtures.unofficialById.getValue("community.lenovo-thinksmart-view-lineageos")
    private val echoFamily get() = BundledProfileFixtures.unofficialById.getValue("community.amazon-echo-show-lineageos18")
    private val echoCronos get() = BundledProfileFixtures.unofficialById.getValue("community.cronos-lineageos18")

    @Test fun thinkSmartMatchesOnlyOwnerInstalledLineageOsAndRejectsStockTeams() {
        val lineageFacts = DeviceFacts(
            model = "Lenovo StarView",
            device = "starfire",
            productVersion = "",
            buildDisplay = "lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0 test-keys",
            lineageDevice = "starfire",
        )
        val resolved = activateUnofficial(thinkSmart, lineageFacts)
        assertEquals("community.lenovo-thinksmart-view-lineageos", resolved.id)
        assertEquals(ScreenOff.KEYEVENT, resolved.screenOff)
        assertEquals(setOf(LocalWake.BUTTON), resolved.localWake)
        assertEquals(setOf("selinux-permissive"), resolved.knownLogNoise)
        assertNull("WebView ABI/provider stays with WebView delivery", resolved.recommendedWebView)
        assertTrue(resolved.evdevButtons.isEmpty())
        assertTrue(resolved.tameVendorCandidates.isEmpty())
        assertTrue(resolved.provisioning.recipeIds.isEmpty())
        val geometry = requireNotNull(resolved.displayGeometry(1280, 800))
        assertEquals(260, geometry.factoryBaseDpi)
        assertEquals(8.0, requireNotNull(geometry.physical).diagonalInches, 0.01)

        val stockCandidates = listOf(
            DeviceFacts(model = "Lenovo StarView", device = "starfire", productVersion = "", buildDisplay = "CD-18781Y_S000123", lineageDevice = ""),
            DeviceFacts(model = "CD-18781Y", device = "starfire", productVersion = "", buildDisplay = "OPM1.171019.019", lineageDevice = ""),
            DeviceFacts(model = "Lenovo StarView", device = "other", productVersion = "", lineageDevice = "starfire"),
            DeviceFacts(model = "Other", device = "starfire", productVersion = "", lineageDevice = "starfire"),
        )
        stockCandidates.forEach { stockFacts ->
            assertUnofficialRejectedOnMismatch(thinkSmart, stockFacts)
        }
    }

    @Test fun echoShowAndSpotFamilyMatchesAllFourLineageOsCodenamesAndRejectsStockFireOs() {
        data class EchoCase(
            val codename: String,
            val model: String,
            val widthPx: Int,
            val heightPx: Int,
            val expectedDiagonalIn: Double,
            val expectedVariant: String,
        )

        val cases = listOf(
            EchoCase("checkers", "Echo Show 5", 960, 480, 5.5, "Echo Show 5"),
            EchoCase("cronos", "Echo Show 5 (2nd Generation)", 960, 480, 5.5, "Echo Show 5"),
            EchoCase("crown", "Echo Show 8", 1280, 800, 8.0, "Echo Show 8"),
            EchoCase("rook", "Echo Spot", 480, 480, 2.5, "Echo Spot"),
        )

        cases.forEach { echo ->
            val byBuildDisplay = DeviceFacts(
                model = echo.model,
                device = echo.codename,
                productVersion = "",
                buildDisplay = "lineage_${echo.codename}-userdebug 11 RQ3A.211001.001 eng.builder test-keys",
                systemDevice = echo.codename,
            )
            val resolved = activateUnofficial(echoFamily, byBuildDisplay)
            assertEquals("community.amazon-echo-show-lineageos18", resolved.id)
            assertEquals(ScreenOff.KEYEVENT, resolved.screenOff)
            assertEquals("Amazon", resolved.manufacturer)
            assertNull("multi-model profile lets Android supply the per-device model name", resolved.model)
            assertEquals(setOf("selinux-permissive"), resolved.knownLogNoise)
            assertNull("WebView ABI/provider stays with WebView delivery", resolved.recommendedWebView)
            assertTrue("camera shutter and buttons stay read-only without evdev grabs", resolved.evdevButtons.isEmpty())
            assertTrue("EchoParts must never be recommended for disabling", resolved.tameVendorCandidates.isEmpty())
            assertTrue("no flash, unlock or ROM recipes", resolved.provisioning.recipeIds.isEmpty())

            val geometry = requireNotNull(resolved.displayGeometry(echo.widthPx, echo.heightPx))
            val physical = requireNotNull(geometry.physical)
            assertEquals(echo.expectedVariant, physical.variant)
            assertEquals(echo.expectedDiagonalIn, physical.diagonalInches, 0.01)

            // User-variant LineageOS builds without a lineage_ prefix in Build.DISPLAY still match via ro.lineage.device.
            val byLineageProp = DeviceFacts(
                model = echo.model,
                device = echo.codename,
                productVersion = "",
                buildDisplay = "RQ3A.211001.001",
                lineageDevice = echo.codename,
                systemDevice = echo.codename,
            )
            val resolvedByProp = activateUnofficial(echoFamily, byLineageProp)
            assertEquals("community.amazon-echo-show-lineageos18", resolvedByProp.id)

            // Stock Fire OS 6/7 (no ro.product.system.device) and hypothetical Android 10+ Fire OS (no LineageOS build) never match.
            assertUnofficialRejectedOnMismatch(
                echoFamily,
                DeviceFacts(
                    model = echo.model,
                    device = echo.codename,
                    productVersion = "",
                    buildDisplay = "NS65751/8851",
                    lineageDevice = "",
                    systemDevice = "",
                ),
            )
            assertUnofficialRejectedOnMismatch(
                echoFamily,
                DeviceFacts(
                    model = echo.model,
                    device = echo.codename,
                    productVersion = "",
                    buildDisplay = "PS8123/4567",
                    lineageDevice = "",
                    systemDevice = echo.codename,
                ),
            )
        }

        // Mismatched codename between system_device and LineageOS build identity must never match.
        assertUnofficialRejectedOnMismatch(
            echoFamily,
            DeviceFacts(
                model = "Echo Show 5",
                device = "checkers",
                productVersion = "",
                buildDisplay = "lineage_rook-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "checkers",
            ),
        )
        // Other Echo Show generations (such as Echo Show 8 Gen 2) are out of scope and must never match.
        assertUnofficialRejectedOnMismatch(
            echoFamily,
            DeviceFacts(
                model = "Echo Show 8 (2nd Generation)",
                device = "monza",
                productVersion = "",
                buildDisplay = "lineage_monza-userdebug 11 RQ3A.211001.001 test-keys",
                lineageDevice = "monza",
                systemDevice = "monza",
            ),
        )
    }

    @Test fun echoShowScreenOffUsesKeycodeSleepThroughScreenControllerAndNeverBlPower() {
        listOf(
            echoFamily to DeviceFacts(
                model = "Echo Show 8",
                device = "crown",
                productVersion = "",
                buildDisplay = "lineage_crown-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "crown",
            ),
            echoCronos to DeviceFacts(
                model = "AMZN Echo Show 5 (2nd Generation)",
                device = "cronos",
                productVersion = "",
                buildDisplay = "lineage_cronos-userdebug 11 RQ3A.211001.001 eng.r0rt1z test-keys",
                systemDevice = "cronos",
            ),
        ).forEach { (candidate, facts) ->
            val profile = activateUnofficial(candidate, facts)
            assertEquals(ScreenOff.KEYEVENT, profile.screenOff)

            val backlight = FakeBacklight(level = 180)
            val power = FakeScreenPower(interactive = true, deviceSecure = false)
            val root = FakeRootShell(
                runResult = true,
                onRun = { cmd ->
                    if (cmd == "input keyevent 223") power.interactive = false
                    if (cmd == "input keyevent 224") power.interactive = true
                },
            )
            val daemon = FakeDaemon()
            val wakeTap = FakeWakeTap()

            val controller = ScreenController(
                backlight = backlight,
                power = power,
                root = root,
                daemon = daemon,
                wakeTap = wakeTap,
                route = profile.screenOff,
                nap = {},
            )

            assertEquals(SleepOutcome.APPLIED, controller.sleep())
            assertEquals(listOf("input keyevent 223"), root.ran)
            assertTrue("keyevent route must not touch bl_power", root.ran.none { "bl_power" in it })
            assertTrue("keyevent route must not arm touch overlay", !wakeTap.armed)
            assertEquals(ScreenOff.KEYEVENT, controller.routeSelection().selected)
            assertFalse(power.interactive)

            assertTrue(controller.wake())
            assertEquals(listOf("input keyevent 223", "input keyevent 224"), root.ran)
            assertEquals(1, power.pulses)
            assertTrue(power.interactive)
            assertEquals("keyevent wake must not alter brightness", 180, backlight.level)
        }
    }

    @Test fun echoShowKeyeventFallsBackToHelperNamedKeyWhenRootDoesNotSleepAndRefusesSecuredDevice() {
        val profile = activateUnofficial(
            echoFamily,
            DeviceFacts(
                model = "Echo Spot",
                device = "rook",
                productVersion = "",
                buildDisplay = "lineage_rook-userdebug 11 RQ3A.211001.001 test-keys",
                systemDevice = "rook",
            ),
        )

        // When root does not sleep the device, ScreenController tries helper KEYEVENT SLEEP.
        val power = FakeScreenPower(interactive = true, deviceSecure = false)
        val daemon = FakeDaemon(
            replies = mapOf("KEYEVENT SLEEP" to "OK"),
            onSend = { cmd -> if (cmd == "KEYEVENT SLEEP") power.interactive = false },
        )
        val controller = ScreenController(
            backlight = FakeBacklight(level = 150),
            power = power,
            root = FakeRootShell(runResult = false),
            daemon = daemon,
            wakeTap = FakeWakeTap(),
            route = profile.screenOff,
            nap = {},
        )
        assertEquals(SleepOutcome.APPLIED, controller.sleep())
        assertEquals(listOf("KEYEVENT SLEEP"), daemon.sent)
        assertFalse(power.interactive)

        // A secured Echo device (PIN/pattern/password) is refused and dimmed to the visible floor instead of sleeping.
        val securedPower = FakeScreenPower(interactive = true, deviceSecure = true)
        val securedBacklight = FakeBacklight(level = 150)
        val securedController = ScreenController(
            backlight = securedBacklight,
            power = securedPower,
            root = FakeRootShell(runResult = true),
            daemon = FakeDaemon(),
            wakeTap = FakeWakeTap(),
            route = profile.screenOff,
            nap = {},
        )
        assertEquals(SleepOutcome.REFUSED, securedController.sleep())
        assertTrue("secured panel stays interactive", securedPower.interactive)
        assertEquals("secured panel dims to visible floor", 10, securedBacklight.level)
    }

    @Test fun schemaAdvertisesLineageAndSystemDeviceFactsAndRejectsCameraShutterSysfsWrites() {
        val fieldDescriptor = ProfileMetadata.schema.fields.single { it.path == "match.any[].all[].field" }
        assertTrue("schema must advertise lineage_device", "lineage_device" in fieldDescriptor.enumValues)
        assertTrue("schema must advertise system_device", "system_device" in fieldDescriptor.enumValues)

        // The camera shutter sysfs override path must remain unallowlisted in ProfileValidator.
        val tampered = echoFamily.document.copy(
            hardware = echoFamily.document.hardware.copy(
                relayBase = "/sys/devices/platform/gpio-keys/disabled_switches",
            ),
            requires = echoFamily.document.requires.copy(
                drivers = echoFamily.document.requires.drivers + "relay.sysfs",
            ),
        )
        val issues = ProfileValidator.validate(tampered, BuildConfig.VERSION_NAME, bundled = false)
        assertTrue(
            "camera shutter sysfs path must be rejected by validator: $issues",
            issues.any { it.path == "hardware.relay_base" && it.severity == ProfileIssueSeverity.ERROR },
        )

        // Neither profile may mention flash/unlock tooling as an action or auto-activate when unpinned.
        listOf(thinkSmart, echoFamily, echoCronos).forEach { loaded ->
            assertFalse(loaded.document.match.fallback)
            assertNotNull(ProfileYaml.parse(ProfileYaml.serialize(loaded.document)).document)
        }
    }

    private fun activateUnofficial(candidate: BundledProfileFixtures.Loaded, facts: DeviceFacts): DeviceProfile {
        val filesDir = scratchDirectory("community-tier-activate").toFile()
        try {
            val registry = registry(filesDir, facts)
            // Unpinned community profile never auto-activates.
            assertEquals("generic", registry.resolveForStartup().profile.id)

            val preview = registry.preview(candidate.rawYaml)
            assertTrue("${candidate.file.name}: ${preview.issues}", preview.compatible)
            val summary = requireNotNull(preview.summary)
            assertTrue("${candidate.file.name} should match $facts", summary.matchesThisDevice)
            assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

            val selected = registry.select(ProfileSelection.Pinned(summary.ref), registry.status().catalogRevision)
            assertTrue("${candidate.file.name} select failed: $selected", selected is ProfileMutation.Success)
            val resolved = registry.resolveForStartup()
            assertTrue(registry.markActivationHealthy(requireNotNull(resolved.activationGeneration)))
            return resolved.profile
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun assertUnofficialRejectedOnMismatch(candidate: BundledProfileFixtures.Loaded, facts: DeviceFacts) {
        val filesDir = scratchDirectory("community-tier-reject").toFile()
        try {
            val registry = registry(filesDir, facts)
            val preview = registry.preview(candidate.rawYaml)
            assertTrue("${candidate.file.name}: ${preview.issues}", preview.compatible)
            val summary = requireNotNull(preview.summary)
            assertFalse("${candidate.file.name} must NOT match $facts", summary.matchesThisDevice)
            assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

            val selected = registry.select(ProfileSelection.Pinned(summary.ref), registry.status().catalogRevision)
            assertTrue("${candidate.file.name} should reject pin on $facts: $selected", selected is ProfileMutation.Rejected)
            assertTrue((selected as ProfileMutation.Rejected).issues.any { it.path == "selection.match" })
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun registry(filesDir: java.io.File, facts: DeviceFacts) = RuntimeProfileRegistry(
        filesDir = filesDir,
        preferences = MemoryPreferences(),
        bundledLoader = BundledProfileFixtures::rawByName,
        facts = facts,
        coreVersion = BuildConfig.VERSION_NAME,
        clock = { 1_000L },
    )

    private class MemoryPreferences : ProfilePreferences {
        private val values = mutableMapOf<String, Any?>()
        override fun getString(key: String, default: String): String = values[key] as? String ?: default
        override fun getLong(key: String, default: Long): Long = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) ->
                if (value == null) this.values.remove(key) else this.values[key] = value
            }
            return true
        }
    }
}
