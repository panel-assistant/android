package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.PanelButtonKeys
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.probe.PassiveProbeSnapshot
import io.panelassistant.android.device.probe.PassiveProfileReportFactory
import io.panelassistant.android.device.probe.readPassiveDeviceFacts
import io.panelassistant.android.input.AccessibilityKeyRouter
import io.panelassistant.android.input.ButtonBus
import io.panelassistant.android.input.EvdevButtonClient
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Caller-level contracts for the Naner Q10 Pro (`sznaner-q10-pro`, Allwinner A133, Android 11)
 * device profile: board/product matching without Build.DISPLAY, rootless F1/F2/F3 rotary knob
 * observation via `sunxi-keyboard`, and single-owner volume boundaries alongside OEM software.
 */
class NanerQ10ProProfileTest {

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val directory = scratchDirectory("naner-q10-pro").toFile()
        val prefs = object : ProfilePreferences {
            private val values = mutableMapOf<String, Any?>()
            override fun getString(key: String, default: String) = values[key] as? String ?: default
            override fun getLong(key: String, default: Long) = values[key] as? Long ?: default
            override fun put(vararg values: Pair<String, Any?>): Boolean {
                this.values.putAll(values)
                return true
            }
        }
        return try {
            RuntimeProfileRegistry(
                filesDir = directory,
                preferences = prefs,
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = BuildConfig.VERSION_NAME,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun matchesBoardExdroidAndProductCeresB3WithoutRequiringBuildDisplay() {
        val unit2Gb = DeviceFacts(
            model = "A133",
            device = "ceres-b3",
            productVersion = "",
            buildDisplay = "",
            hardware = "sun50iw10p1",
            board = "exdroid",
            product = "ceres_b3",
        )
        val unit4Gb = DeviceFacts(
            model = "A133",
            device = "ceres-b3",
            productVersion = "",
            buildDisplay = "unexpected-custom-display-string",
            board = "EXDROID",
            product = "CERES_B3",
        )
        val loaded = BundledProfileFixtures.bundledById.getValue("sznaner-q10-pro")

        for (facts in listOf(unit2Gb, unit4Gb)) {
            val resolved = resolve(facts)
            assertEquals("sznaner-q10-pro", resolved.profile.id)
            assertEquals(loaded.rawSha256, resolved.profile.revision)
            assertEquals("Naner", resolved.profile.manufacturer)
            assertEquals("Q10 Pro", resolved.profile.model)
            assertEquals("Naner Q10 Pro", resolved.profile.displayName)
        }

        // Must never depend on unverified/reconstructed Build.DISPLAY strings.
        val matchFields = loaded.document.match.any.flatMap { group -> group.all.map { it.field } }.toSet()
        assertEquals(setOf(ProfileFact.BOARD, ProfileFact.PRODUCT), matchFields)
        assertFalse(ProfileFact.BUILD_DISPLAY in matchFields)
    }

    @Test fun rejectsPartialOrUnrelatedAllwinnerIdentities() {
        val nonMatching = listOf(
            // Generic Allwinner A133 without board/product confirmation
            DeviceFacts(model = "A133", device = "ceres-b3", productVersion = ""),
            // Same board, different product
            DeviceFacts(model = "A133", device = "ceres-b1", productVersion = "", board = "exdroid", product = "ceres_b1"),
            // Same board, missing product
            DeviceFacts(model = "A133", device = "ceres-b3", productVersion = "", board = "exdroid", product = ""),
            // Same product, different board
            DeviceFacts(model = "A133", device = "ceres-b3", productVersion = "", board = "other", product = "ceres_b3"),
            // Same product, missing board
            DeviceFacts(model = "A133", device = "ceres-b3", productVersion = "", board = "", product = "ceres_b3"),
            // Hyphenated device value placed in product must not match underscore ceres_b3
            DeviceFacts(model = "A133", device = "ceres-b3", productVersion = "", board = "exdroid", product = "ceres-b3"),
        )
        for (facts in nonMatching) {
            val resolved = resolve(facts)
            assertEquals("Unexpected match for $facts", "generic", resolved.profile.id)
        }
    }

    @Test fun mapsRotaryF1F2F3RootlesslyWithoutGrabbingOrDoublingVolumeOwnership() {
        val resolved = resolve(
            DeviceFacts(
                model = "A133",
                device = "ceres-b3",
                productVersion = "",
                board = "exdroid",
                product = "ceres_b3",
            ),
        )
        val profile: DeviceProfile = resolved.profile
        val document = BundledProfileFixtures.bundledById.getValue("sznaner-q10-pro").document

        assertEquals("sznaner-q10-pro", profile.id)
        assertEquals(SuForm.NONE, profile.suForm)
        assertFalse(profile.appCanSu)
        assertEquals(ScreenOff.BRIGHTNESS_ZERO, profile.screenOff)
        assertEquals(setOf("input.android-keys", "screen.brightness-zero"), document.requires.drivers)
        assertEquals(PanelButtonKeys.PROFILED, profile.buttonKeys())
        assertEquals(setOf("com.sznaner.bgmz9"), profile.vendorHomePackages)

        // Single-owner volume invariants: never grab sunxi-keyboard, never bind rotary keys to
        // Android volume keycodes, and never list OEM rotary/audio packages as disabled.
        assertEquals(3, profile.evdevButtons.size)
        assertTrue(profile.evdevButtons.all { it.deviceName == "sunxi-keyboard" && !it.grab && !it.sw && it.node.isEmpty() })
        assertEquals(
            listOf(59 to "KEYCODE_F1", 60 to "KEYCODE_F2", 61 to "KEYCODE_F3"),
            profile.evdevButtons.map { it.code to it.eventType },
        )
        val volumeKeycodes = setOf("KEYCODE_VOLUME_UP", "KEYCODE_VOLUME_DOWN", "KEYCODE_MUTE")
        assertTrue(profile.evdevButtons.none { it.eventType in volumeKeycodes })
        assertTrue("OEM rotary/audio packages must stay intact", document.provisioning.packages.isEmpty())
        val descriptor = PanelAssistantChannelCatalog.buttonDescriptor(profile.evdevButtons.mapTo(linkedSetOf()) { it.eventType })
        assertTrue(requireNotNull(descriptor.options).containsAll(listOf("keycode_f1", "keycode_f2", "keycode_f3")))

        // Exercise the real PaneldService / PanelAccessibilityService input entry points.
        val emitted = mutableListOf<String>()
        val subscription = ButtonBus.subscribe(emitted::add)
        try {
            EvdevButtonClient.start(profile.evdevButtons)
            assertEquals("Rootless android-keys must not start helper daemon", EvdevButtonClient.State.STOPPED, EvdevButtonClient.snapshot().state)

            // Counter-clockwise (F1=59), clockwise (F2=60), press (F3=61) on sunxi-keyboard:
            // dispatched unconsumed (returns false) on DOWN with repeat 0; repeats and UP ignored.
            for ((code, name) in listOf(59 to "KEYCODE_F1", 60 to "KEYCODE_F2", 61 to "KEYCODE_F3")) {
                assertFalse(AccessibilityKeyRouter.dispatch("sunxi-keyboard", code, down = true, repeatCount = 0, eventType = name))
                assertFalse(AccessibilityKeyRouter.dispatch("sunxi-keyboard", code, down = true, repeatCount = 1, eventType = name))
                assertFalse(AccessibilityKeyRouter.dispatch("sunxi-keyboard", code, down = false, repeatCount = 0, eventType = name))
            }

            // Same keycodes on an external keyboard or unnamed device must not impersonate the knob.
            for (other in listOf("USB keyboard", "sunxi-keyboard-other", null)) {
                assertFalse(AccessibilityKeyRouter.dispatch(other, 59, down = true, repeatCount = 0, eventType = "KEYCODE_F1"))
                assertFalse(AccessibilityKeyRouter.dispatch(other, 60, down = true, repeatCount = 0, eventType = "KEYCODE_F2"))
                assertFalse(AccessibilityKeyRouter.dispatch(other, 61, down = true, repeatCount = 0, eventType = "KEYCODE_F3"))
            }

            assertEquals(listOf("KEYCODE_F1", "KEYCODE_F2", "KEYCODE_F3"), emitted)
        } finally {
            EvdevButtonClient.stop()
            subscription.close()
        }
    }

    @Test fun yamlRoundTripsCleanlyAndPassiveProbeReportsBoardAndProductFacts() {
        val document = BundledProfileFixtures.bundledById.getValue("sznaner-q10-pro").document
        val serialized = ProfileYaml.serialize(document)
        val parsed = ProfileYaml.parse(serialized)
        assertEquals(emptyList<ProfileIssue>(), parsed.issues)
        assertEquals(document, parsed.document)
        assertEquals(
            emptyList<ProfileIssue>(),
            ProfileValidator.validate(requireNotNull(parsed.document), BuildConfig.VERSION_NAME, bundled = true),
        )

        val facts = readPassiveDeviceFacts(
            model = "A133",
            device = "ceres-b3",
            board = "exdroid",
            product = "ceres_b3",
            systemProp = { "" },
        )
        assertEquals("exdroid", facts.board)
        assertEquals("ceres_b3", facts.product)
        val report = PassiveProfileReportFactory.create(
            PassiveProbeSnapshot(
                generatedAtEpochMs = 1_000L,
                facts = facts,
                androidSdk = 30,
                abis = listOf("armeabi-v7a"),
                board = "exdroid",
                hardware = "sun50iw10p1",
                widthPx = 1280,
                heightPx = 800,
                densityDpi = 160,
                sensors = emptySet(),
                ledJniReadable = false,
                ws2812PwmReadable = false,
                sysfsRgbReadable = false,
                cpuGovernors = emptyList(),
            ),
        )
        assertEquals("exdroid", report.observations.single { it.path == "match.any[].all[].field = board" }.value)
        assertEquals("ceres_b3", report.observations.single { it.path == "match.any[].all[].field = product" }.value)
    }
}
