package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.sensors.ProximityCalibrationEngine
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.WebViewUpdate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Schema, matching, WebView ABI/provider, and inverted-proximity verification for the cordoned-off
 * owner-provisioned Aqara MagicPad S1 and MagicPad S1 Pro profiles.
 */
class AqaraMagicPadProfilesTest {
    private val magicPadS1 get() = BundledProfileFixtures.unofficialById.getValue("community.aqara-magicpad-s1")
    private val magicPadS1Pro get() = BundledProfileFixtures.unofficialById.getValue("community.aqara-magicpad-s1-pro")

    @Test fun magicPadS1ValidatesMatchesAndEnforcesArmeabiV7aInvertedProximityAndNoRelays() {
        val issues = ProfileValidator.validate(magicPadS1.document, coreVersion = BuildConfig.VERSION_NAME, bundled = false)
        assertTrue("MagicPad S1 profile must validate cleanly: $issues", issues.none { it.severity == ProfileIssueSeverity.ERROR })
        assertEquals(ProfileMaturity.DRAFT, magicPadS1.document.metadata.maturity)
        assertNotNull(ProfileYaml.parse(ProfileYaml.serialize(magicPadS1.document)).document)

        val s1Facts = DeviceFacts(
            model = "QUAD-CORE R311 perf",
            device = "lily-perf",
            productVersion = "",
            buildDisplay = "OPM1.171019.026",
        )
        val resolved = activateUnofficial(magicPadS1, s1Facts)
        assertEquals("community.aqara-magicpad-s1", resolved.id)
        assertEquals("Aqara", resolved.manufacturer)
        assertEquals("MagicPad S1", resolved.model)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse(resolved.appCanSu)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals(LedMechanism.NONE, resolved.ledMechanism)
        assertEquals(false, resolved.cameraDeclared)
        assertNull("MagicPad S1 has no onboard relays", resolved.relayBase)
        assertNull("MagicPad S1 has no relay count", resolved.relayCount)
        assertTrue(resolved.relayGpioControl.isEmpty())
        assertNull("Helper EZSP targets /dev/ttyS5, not S1 /dev/ttyS2", resolved.ezspMode)
        assertTrue(resolved.provisioning.recipeIds.isEmpty())

        // Inverted TYPE_PROXIMITY (Si1151: > 0 = near, <= 0 = clear; ranged mode admits any positive reading).
        val cal = requireNotNull(resolved.proximityCalibration)
        assertEquals(2, cal.formatVersion)
        assertEquals("ranged", cal.mode)
        assertEquals(0f, cal.clearRaw, 0f)
        assertEquals(1f, cal.nearRaw, 0f)
        assertInvertedPositiveNearDelivery(cal)

        // 32-bit armeabi-v7a only, AOSP com.android.webview capped at Chromium 138.
        val webView = resolved.webViewPolicy
        assertEquals(setOf("armeabi-v7a"), webView.abis)
        assertEquals(setOf("com.android.webview"), webView.providers)
        assertEquals(138, webView.maxMajor)
        assertTrue(webView.admitsPackage("com.android.webview"))
        assertFalse(webView.admitsPackage("com.google.android.webview"))
        assertTrue(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("armeabi-v7a"), webView))
        assertFalse(WebViewUpdate.abisCompatible(setOf("armeabi-v7a"), setOf("arm64-v8a"), webView))

        // Must never match S1 Pro or unrelated devices.
        assertUnofficialRejectedOnMismatch(
            magicPadS1,
            DeviceFacts(model = "AIP10A", device = "tb8788p1_64_bsp", productVersion = "", buildDisplay = "PF130I.O1.V10.32.RC-V01.8788"),
        )
        assertUnofficialRejectedOnMismatch(
            magicPadS1,
            DeviceFacts(model = "Other", device = "lily-perf", productVersion = "", buildDisplay = "OPM1.171019.026"),
        )
    }

    @Test fun magicPadS1ProValidatesMatchesAndEnforcesDualAbiInvertedProximityAndNoZigbeeOrRelays() {
        val issues = ProfileValidator.validate(magicPadS1Pro.document, coreVersion = BuildConfig.VERSION_NAME, bundled = false)
        assertTrue("MagicPad S1 Pro profile must validate cleanly: $issues", issues.none { it.severity == ProfileIssueSeverity.ERROR })
        assertEquals(ProfileMaturity.DRAFT, magicPadS1Pro.document.metadata.maturity)
        assertNotNull(ProfileYaml.parse(ProfileYaml.serialize(magicPadS1Pro.document)).document)

        val byDevice = DeviceFacts(
            model = "AIP10A",
            device = "tb8788p1_64_bsp",
            productVersion = "",
            buildDisplay = "PF130I.O1.V10.32.RC-V01.8788",
        )
        val resolved = activateUnofficial(magicPadS1Pro, byDevice)
        assertEquals("community.aqara-magicpad-s1-pro", resolved.id)
        assertEquals("Aqara", resolved.manufacturer)
        assertEquals("MagicPad S1 Pro", resolved.model)
        assertEquals(SuForm.NONE, resolved.suForm)
        assertFalse(resolved.appCanSu)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, resolved.screenOff)
        assertEquals(LedMechanism.NONE, resolved.ledMechanism)
        assertNull("MagicPad S1 Pro has no relays", resolved.relayBase)
        assertNull("MagicPad S1 Pro has no relay count", resolved.relayCount)
        assertTrue(resolved.relayGpioControl.isEmpty())
        assertNull("MagicPad S1 Pro has no Zigbee radio", resolved.ezspMode)
        assertNull("MagicPad S1 Pro has no Zigbee gateway dir", resolved.zigbeeGatewayDir)
        assertTrue(resolved.provisioning.recipeIds.isEmpty())

        // Also matches AIP10A paired with PF130I.* build display.
        val byBuildDisplay = DeviceFacts(
            model = "AIP10A",
            device = "custom_device",
            productVersion = "",
            buildDisplay = "PF130I.O1.V10.32.RC-V01.8788",
        )
        assertEquals("community.aqara-magicpad-s1-pro", activateUnofficial(magicPadS1Pro, byBuildDisplay).id)

        // Inverted TYPE_PROXIMITY (STK3x1x / EPL2219: > 0 = near, <= 0 = clear; ranged mode admits any positive reading).
        val cal = requireNotNull(resolved.proximityCalibration)
        assertEquals(2, cal.formatVersion)
        assertEquals("ranged", cal.mode)
        assertEquals(0f, cal.clearRaw, 0f)
        assertEquals(1f, cal.nearRaw, 0f)
        assertInvertedPositiveNearDelivery(cal)

        // Dual arm64-v8a + armeabi-v7a, AOSP com.android.webview.
        val webView = resolved.webViewPolicy
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), webView.abis)
        assertEquals(setOf("com.android.webview"), webView.providers)
        assertNull(webView.maxMajor)
        assertTrue(webView.admitsPackage("com.android.webview"))
        assertFalse(webView.admitsPackage("com.google.android.webview"))
        assertTrue(WebViewUpdate.abisCompatible(setOf("arm64-v8a", "armeabi-v7a"), setOf("arm64-v8a", "armeabi-v7a"), webView))
        assertFalse(WebViewUpdate.abisCompatible(setOf("arm64-v8a", "armeabi-v7a"), setOf("armeabi-v7a"), webView))

        // Must never match S1 or generic MediaTek tablets.
        assertUnofficialRejectedOnMismatch(
            magicPadS1Pro,
            DeviceFacts(model = "QUAD-CORE R311 perf", device = "lily-perf", productVersion = "", buildDisplay = "OPM1.171019.026"),
        )
        assertUnofficialRejectedOnMismatch(
            magicPadS1Pro,
            DeviceFacts(model = "GenericTablet", device = "tb8788p1_64_bsp", productVersion = "", buildDisplay = "PPR1.180610.011"),
        )
    }

    private fun assertInvertedPositiveNearDelivery(cal: ProfileProximityCalibration) {
        val engine = ProximityCalibrationEngine(
            ProximityCalibrationEngine.Calibration(
                version = cal.formatVersion,
                mode = ProximityCalibrationEngine.Mode.RANGED,
                clearRaw = cal.clearRaw,
                nearRaw = cal.nearRaw,
                nearEnter = cal.nearEnter,
                clearExit = cal.clearExit,
                debounceMs = cal.debounceMs.toLong(),
                clearArmMs = cal.clearArmMs.toLong(),
                minimumNearMs = cal.minimumNearMs.toLong(),
                maximumNearMs = cal.maximumNearMs.toLong(),
                cooldownMs = cal.cooldownMs.toLong(),
                presenceSupported = cal.presenceSupported,
            ),
        )
        var t = 1_000L
        fun feed(raw: Float, count: Int) {
            repeat(count) {
                val res = engine.observe(raw, t)
                assertTrue("sample $raw must stay available: ${res.message}", res.available)
                t += 250L
            }
        }

        // Clear baseline at 0f settles across two 2 s confirmation blocks to near=false.
        feed(0f, 24)
        assertEquals(false, engine.current().near)

        // Positive readings (1f, 5f, 200f) must NEVER drop the source and must deliver near=true.
        for (positive in listOf(1f, 5f, 200f)) {
            feed(positive, 24)
            assertEquals("positive reading $positive must report near=true", true, engine.current().near)
        }

        // Returning to 0f clears presence again without losing the source.
        feed(0f, 24)
        assertEquals(false, engine.current().near)
    }

    private fun activateUnofficial(candidate: BundledProfileFixtures.Loaded, facts: DeviceFacts): DeviceProfile {
        val filesDir = scratchDirectory("aqara-activate-${candidate.document.id}").toFile()
        try {
            val registry = registry(filesDir, facts)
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
        val filesDir = scratchDirectory("aqara-reject-${candidate.document.id}").toFile()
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
