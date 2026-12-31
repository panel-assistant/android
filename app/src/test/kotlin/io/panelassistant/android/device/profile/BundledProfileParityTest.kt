package io.panelassistant.android.device.profile

import io.panelassistant.android.testsupport.scratchDirectory

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.audio.MicrophonePresence
import io.panelassistant.android.audio.MicrophoneStatus
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.snakeyaml.engine.v2.api.Dump
import org.snakeyaml.engine.v2.api.DumpSettings
import org.snakeyaml.engine.v2.api.Load
import org.snakeyaml.engine.v2.api.LoadSettings
import org.snakeyaml.engine.v2.schema.JsonSchema

/**
 * Contract for the actual YAML catalog packaged into the APK. The catalog bytes, not deleted Kotlin
 * singletons, are the authority for identity, matching, capabilities, and immutable revisions.
 */
class BundledProfileParityTest {
    private val bundled get() = BundledProfileFixtures.bundled
    private val bundledById get() = BundledProfileFixtures.bundledById

    /**
     * `has_native_navbar` gates whether `Native` may be chosen at all, and choosing it on a panel with
     * no system bar leaves no navigation. Only verified hardware declares true; an omitted field
     * delegates to firmware probing rather than declaring an absent bar.
     */
    @Test fun onlyVerifiedHardwareDeclaresANativeNavigationBar() {
        assertEquals(
            setOf("wf1589t"),
            bundled.filter { it.document.platform.hasNativeNavbar == true }.map { it.document.id }.toSet(),
        )
        // Generic must stay conservative: unknown hardware is not assumed to have a system bar.
        assertNull(bundledById.getValue("generic").document.platform.hasNativeNavbar)
        assertEquals(false, bundledById.getValue("nspanel-pro").document.platform.hasNativeNavbar)
        // The declaration reaches the resolved profile, not just the parsed document.
        assertEquals(true, bundledById.getValue("wf1589t").profile().hasNativeNavbar)
        assertEquals(false, bundledById.getValue("nspanel-pro").profile().hasNativeNavbar)
    }

    @Test fun theNativeNavbarFieldIsDescribedToTheProfileEditorAndRejectsUnknownSiblings() {
        val descriptor = ProfileMetadata.schema.fields.single { it.path == "platform.has_native_navbar" }
        assertEquals("boolean", descriptor.type)
        assertFalse("an unverified profile must be able to omit it", descriptor.required)

        // The platform allowlist stays closed: adding one key must not open the block to any other.
        val raw = ProfileYaml.serialize(bundledById.getValue("wf1589t").document)
            .replace("  has_native_navbar: true", "  has_native_navbar: true\n  has_teleporter: true")
        val rejected = ProfileYaml.parse(raw)
        assertNull(rejected.document)
        assertTrue(rejected.issues.any { it.path == "platform.has_teleporter" && it.message == "Unknown field." })
    }

    /**
     * A microphone is only declared for hardware whose capture chain has actually produced audio.
     * The weaker signals lie: on 2026-08-28 every panel probed reported `android.hardware.microphone`
     * and offered `AUDIO_DEVICE_IN_BUILTIN_MIC` in its audio policy, while the analog capture device
     * returned digital silence with the codec's own `Capture MIC Path` set to `Main Mic`.
     *
     * But a capture can lie about its own shape, and this one did. That probe read two channels,
     * because two is what the analog device accepts, and concluded the NSPanel Pro had no microphone.
     * Its PDM capture device accepts **two to eight**, and only channels 2 and 3 carry the part; the
     * first pair is dead and yields a stationary floor that reads exactly like an idle ADC. Captured
     * with all eight on 2026-08-31, channels 2 and 3 returned real room audio on three panels — two
     * 86P and one 120P — comparable to the WF1589T. So the NSPanel Pro declares a microphone too.
     *
     * The lesson the contract now carries is not "trust captures over flags". It is that a capture
     * proves a microphone only when it covers every channel of every capture device on the card, and
     * is scored against known-good hardware. A negative from a subset of channels proves nothing, and
     * it is more dangerous than a wrong flag because it looks like evidence.
     */
    @Test fun provenCaptureDeclaresAMicrophoneAndOmissionLeavesItToThePanel() {
        // `true` records proof, so these arm voice without the panel's own capture check.
        assertEquals(
            setOf("wf1589t", "nspanel-pro", "nspanel-pro-gen2", "s9e", "shelly-wall-display-x2i", "smt1019", "tpa10", "meta-portal-10-gen2"),
            bundled.filter { it.document.hardware.microphoneDeclared == true }.map { it.document.id }.toSet(),
        )
        // No bundled board has a microphone shown not to work, so none hides voice outright: every other
        // profile leaves the answer to what Android reports, checked by the panel (present hardware is
        // offered and the panel proves it).
        assertEquals(emptySet<String>(), bundled.filter { it.document.hardware.microphoneDeclared == false }.map { it.document.id }.toSet())
        assertNull(bundledById.getValue("generic").document.hardware.microphoneDeclared)
        // The declaration reaches the profile the service resolves presence from, not just the parsed document.
        assertEquals(true, bundledById.getValue("wf1589t").profile().microphoneDeclared)
        assertEquals(true, bundledById.getValue("nspanel-pro").profile().microphoneDeclared)
        assertEquals(true, bundledById.getValue("shelly-wall-display-x2i").profile().microphoneDeclared)
        // The Electron WF2489T reports device `wf2489t` and resolves to the SMT1019 profile, so an owner of
        // that panel is offered voice without editing a profile.
        assertEquals(true, resolve(DeviceFacts("rk3576_u", "wf2489t", "")).profile.microphoneDeclared)
        // TPA10 speech is proven on the existing canonical mono route. Resolve the observed device
        // identity through the startup registry, then the same presence/status contract voice uses.
        val tpa10 = resolve(DeviceFacts("TPA10", "tpa10", "rk30sdk"))
        assertEquals("tpa10", tpa10.profile.id)
        val microphone = MicrophonePresence.resolve(tpa10.profile.microphoneDeclared, deviceReports = true)
        assertEquals(MicrophonePresence.PROVEN, microphone)
        assertTrue(MicrophoneStatus(microphone).usable)
    }

    @Test fun onlyBatteryBackedProfilesDeclareARealBattery() {
        assertEquals(
            setOf("amazon-fire-hd-10-trona", "meta-portal-go"),
            bundled.filter { it.document.hardware.batteryDeclared == true }.map { it.document.id }.toSet(),
        )
        assertNull(bundledById.getValue("generic").document.hardware.batteryDeclared)
        assertNull(bundledById.getValue("nspanel-pro").document.hardware.batteryDeclared)
        val portalGo = resolve(DeviceFacts("Portal Go", "terry", ""))
        assertEquals("meta-portal-go", portalGo.profile.id)
        assertEquals(true, portalGo.profile.batteryDeclared)
        val descriptor = ProfileMetadata.schema.fields.single { it.path == "hardware.battery" }
        assertEquals("boolean", descriptor.type)
        assertFalse(descriptor.required)
    }

    /**
     * A camera is declared for the boards that carry one, which is what makes the camera trial
     * reachable at all: `hardware.camera` is the gate in front of the camera settings, the foreground
     * service, the snapshot route, the RTSP transport and the two Home Assistant entities. Both of
     * these panels were probed on 2026-08-28 and each carries a GalaxyCore sensor with a working
     * hardware AVC encoder behind it.
     *
     * Every other bundled profile omits the key, which since 2026-09-04 means "ask Android" rather than
     * "no camera": a declaration forces the capability on or off, and its absence defers to enumeration
     * so that a camera the platform can already see does not need a hand-written profile. What this test
     * pins is therefore the declarations themselves, not the resolved capability, which no longer lives
     * in the profile at all.
     */
    @Test fun onlyHardwareWithACameraDeclaresOne() {
        assertEquals(
            setOf("tpa10", "wf1589t", "meta-portal-10-gen2"),
            bundled.filter { it.document.hardware.cameraDeclared == true }.map { it.document.id }.toSet(),
        )
        // Neither declares the key. For the generic fallback that is the point of the change: an
        // unknown board is exactly the one whose camera nobody has written a profile for, so it must
        // defer to Android rather than assert an absence it cannot know. `false` would be a claim.
        assertNull(bundledById.getValue("generic").document.hardware.cameraDeclared)
        assertNull(bundledById.getValue("nspanel-pro").document.hardware.cameraDeclared)
        // The declaration must reach the resolved profile, not stop at the document: a profile that
        // parses a camera but resolves without one enables nothing. Resolution into the capability the
        // camera surfaces gate on happens above this layer, where enumeration is combined in.
        assertEquals(true, bundledById.getValue("tpa10").profile().cameraDeclared)
        assertEquals(true, bundledById.getValue("wf1589t").profile().cameraDeclared)
        assertNull(bundledById.getValue("nspanel-pro").profile().cameraDeclared)
        // The Portal family profile covers models nobody has checked, so it leaves both to the panel.
        assertNull(bundledById.getValue("meta-portal").document.hardware.cameraDeclared)
        assertNull(bundledById.getValue("meta-portal").document.hardware.microphoneDeclared)
    }

    /**
     * `hardware.camera` and `hardware.microphone` declare what the board physically has. They are
     * deliberately independent: the TPA10 carries a camera whose capture chain has never been proven,
     * and the WF1589T carries both, so a single combined flag would misdescribe at least one of them.
     * Which profiles declare what is asserted above against real catalog content; these assertions
     * drive the parser from constructed YAML, so both keys are covered from both directions.
     */

    /**
     * A camera panel must say where its lens is. The camera-in-use light is an arc centred on the lens,
     * so without this it is centred on a default that is wrong on both boards — measured from
     * photographs, the lens sits 63 px above the active area on the TPA10 and 43 px on the WF1589T, and
     * the arc visibly missed on each until they were declared. A board with no camera declares nothing.
     */
    @Test fun everyCameraPanelDeclaresWhereItsLensIs() {
        // The Portal 10" (2nd gen) lights its own hardware green camera LED (`hardware.camera_own_light: true`),
        // so ha-paneld draws no on-screen arc and no horizontal lens position is needed for it.
        val cameras = bundled.filter {
            it.document.hardware.cameraDeclared == true && it.document.id !in OFF_CENTRE_LENS_IDS
        }
        assertTrue("this test is vacuous without a camera profile", cameras.isNotEmpty())
        cameras.forEach {
            val offset = it.document.hardware.cameraLensOffsetPx
            assertNotNull("${it.document.id} declares a camera but not where the lens is", offset)
            assertTrue("${it.document.id}: a lens offset must be a real distance", offset!! > 0)
        }
        assertEquals(63, bundledById.getValue("tpa10").document.hardware.cameraLensOffsetPx)
        assertEquals(43, bundledById.getValue("wf1589t").document.hardware.cameraLensOffsetPx)
        // It reaches the resolved profile the indicator reads, not just the parsed document.
        assertEquals(63, bundledById.getValue("tpa10").profile().cameraLensOffsetPx)
        // A board with no camera has no lens to describe.
        assertNull(bundledById.getValue("nspanel-pro").document.hardware.cameraLensOffsetPx)
        assertNull(bundledById.getValue("generic").document.hardware.cameraLensOffsetPx)
    }

    @Test fun theLensOffsetIsDescribedToTheEditorAndSurvivesARoundTrip() {
        val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == "hardware.camera_lens_offset_px" }
        assertNotNull("the lens offset must be described to the profile editor", descriptor)
        assertEquals("integer", descriptor!!.type)
        assertFalse("a board with no camera must be able to omit it", descriptor.required)

        val document = bundledById.getValue("tpa10").document
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(document)).document)
        assertEquals(63, reparsed.hardware.cameraLensOffsetPx)
        assertEquals(document, reparsed)
    }

    @Test fun cameraAndMicrophoneAreDeclaredIndependentlyAndSurviveARoundTrip() {
        listOf("hardware.camera", "hardware.microphone").forEach { path ->
            // singleOrNull, not single: a missing descriptor must fail this assertion rather than
            // throw out of the test, so the absence is reported as a defect and not as a broken test.
            val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == path }
            assertNotNull("$path must be described to the profile editor", descriptor)
            assertEquals("boolean", descriptor!!.type)
            assertFalse("hardware without the part must be able to omit $path", descriptor.required)
        }

        // The generic profile declares neither key, so it is the witness for what omission means: for
        // both, null asks Android. Serialization must preserve that, or a round trip would turn "ask
        // Android" into an explicit refusal.
        val none = bundledById.getValue("generic").document
        assertNull(none.hardware.cameraDeclared)
        assertNull(none.hardware.microphoneDeclared)
        val noneReparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(none)).document)
        assertNull("an omitted camera key must not gain a value across a round trip", noneReparsed.hardware.cameraDeclared)
        assertNull("an omitted microphone key must not gain a value across a round trip", noneReparsed.hardware.microphoneDeclared)
        val dead = none.copy(hardware = none.hardware.copy(microphoneDeclared = false))
        assertEquals("a microphone shown not to work stays declared", false,
            requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(dead)).document).hardware.microphoneDeclared)

        // A microphone without a camera is the case that matters, and it must survive serialization.
        val base = bundledById.getValue("nspanel-pro").document
        val micOnly = base.copy(hardware = base.hardware.copy(microphoneDeclared = true))
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(micOnly)).document)
        assertEquals("a microphone declaration must survive the round trip", true, reparsed.hardware.microphoneDeclared)
        assertNull("a microphone must not imply a camera", reparsed.hardware.cameraDeclared)
        assertEquals(micOnly, reparsed)

        // The declaration must reach the capability the settings gate on, not stop at the document.
        val micProfile = DataDeviceProfile(
            document = micOnly, productVersion = "", revision = "test", trustedBundledContent = true,
        )
        assertEquals(true, micProfile.microphoneDeclared)
        assertNull(micProfile.cameraDeclared)

        // Adding two keys must not open the hardware block to a third.
        val rejected = ProfileYaml.parse(
            ProfileYaml.serialize(micOnly).replace("  microphone: true", "  microphone: true\n  periscope: true")
        )
        assertNull(rejected.document)
        assertTrue(rejected.issues.any { it.path == "hardware.periscope" && it.message == "Unknown field." })
    }

    @Test fun omittedNavbarRemainsProbeableAcrossProfileRoundTrip() {
        val generic = bundledById.getValue("generic").document
        assertNull(generic.platform.hasNativeNavbar)
        for (declaration in listOf(null, false, true)) {
            val document = generic.copy(platform = generic.platform.copy(hasNativeNavbar = declaration))
            val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(document)).document)
            assertEquals(declaration, reparsed.platform.hasNativeNavbar)
            assertEquals(declaration, DataDeviceProfile(
                document = reparsed, productVersion = "", revision = "test", trustedBundledContent = true,
            ).hasNativeNavbar)
        }
    }

    @Test fun aSpeakerIsPresentUnlessDeclaredAbsentAndOnlyAbsenceIsWritten() {
        val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == "hardware.speaker" }
        assertNotNull("hardware.speaker must be described to the profile editor", descriptor)
        assertFalse(descriptor!!.required)

        // Present hardware is offered: every bundled profile omits the key and has a speaker, and the
        // canonical form of each stays exactly as it was.
        bundled.forEach { profile ->
            assertTrue(profile.document.id, profile.document.hardware.hasSpeaker)
            assertFalse(profile.document.id, ProfileYaml.serialize(profile.document).contains("speaker:"))
        }

        val base = bundledById.getValue("nspanel-pro").document
        val silent = base.copy(hardware = base.hardware.copy(hasSpeaker = false))
        val yaml = ProfileYaml.serialize(silent)
        assertTrue(yaml.contains("  speaker: false"))
        val reparsed = requireNotNull(ProfileYaml.parse(yaml).document)
        assertEquals(silent, reparsed)
        assertFalse(
            DataDeviceProfile(document = reparsed, productVersion = "", revision = "test", trustedBundledContent = true).hasSpeaker,
        )
    }

    @Test fun theNativeNavbarDeclarationSurvivesASerializeParseRoundTrip() {
        val document = bundledById.getValue("wf1589t").document
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(document)).document)
        assertEquals(true, reparsed.platform.hasNativeNavbar)
        assertEquals(document, reparsed)

        val plain = bundledById.getValue("nspanel-pro").document
        val plainReparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(plain)).document)
        assertEquals(false, plainReparsed.platform.hasNativeNavbar)
    }

    @Test fun aProfileThatOmitsEveryOptionalListReadsBackAsItWasWritten() {
        val optional = ProfileMetadata.schema.fields
            .filter { !it.required && it.type.endsWith("[]") }.map { it.path.removeSuffix("[]") }.toSet()
        fun strip(value: Any?, path: String): Any? = when (value) {
            is Map<*, *> -> value.mapKeys { (key, _) -> if (path.isEmpty()) "$key" else "$path.$key" }
                .filterKeys { it !in optional }.entries.associate { (at, child) -> at.substringAfterLast('.') to strip(child, at) }
            is List<*> -> value.map { strip(it, "$path[]") }
            else -> value
        }
        val load = Load(LoadSettings.builder().setSchema(JsonSchema()).build())
        val dump = Dump(DumpSettings.builder().setSchema(JsonSchema()).build())
        for (loaded in bundled) {
            val sparse = ProfileYaml.parse(dump.dumpToString(strip(load.loadFromString(loaded.rawYaml), "")))
            val document = requireNotNull(sparse.document) { "${loaded.document.id}: ${sparse.issues}" }
            assertTrue(loaded.document.id, document.metadata.testedFirmware.isEmpty() && document.metadata.limitations.isEmpty())
            val reread = ProfileYaml.parse(ProfileYaml.serialize(document))
            assertEquals("${loaded.document.id}: ${reread.issues}", document, reread.document)
        }
    }

    @Test fun vendorHomePackagesSurviveASerializeParseRoundTrip() {
        val shelly = bundledById.getValue("shelly-wall-display-x2i").document
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(shelly)).document)
        assertEquals(listOf("cloud.shelly.stargate"), reparsed.platform.launcher.vendorHomePackages)
        assertEquals(shelly, reparsed)
    }

    @Test fun ezspModeIsAllowlistedDescribedAndRoundTrippedButNoBundledProfileDeclaresIt() {
        val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == "hardware.ezsp_mode" }
        assertNotNull("hardware.ezsp_mode must be described to the profile editor", descriptor)
        assertEquals("enum", descriptor!!.type)
        assertFalse(descriptor.required)
        assertEquals(listOf("115200_XON", "115200_RTS", "57600_XON", "AUTO"), descriptor.enumValues)

        // The Zigbee router drives the vendor gateway; no bundled profile arms the native EZSP router.
        bundled.forEach { assertNull("${it.document.id} declares ezsp_mode", it.document.hardware.ezspMode) }
        val nspanel = bundledById.getValue("nspanel-pro").profile()
        assertTrue(nspanel.hasZigbeeRadio)
        assertEquals("/vendor/bin/siliconlabs_host", nspanel.zigbeeGatewayDir)
        assertFalse(bundledById.getValue("nspanel-pro-gen2").profile().hasZigbeeRadio)
        assertFalse(bundledById.getValue("tpa10").profile().hasZigbeeRadio)

        // A stored profile that still declares it parses, keeps the value, and gains no router from it.
        val declared = bundledById.getValue("tpa10").document.let {
            it.copy(hardware = it.hardware.copy(ezspMode = "AUTO"))
        }
        val reparsed = requireNotNull(ProfileYaml.parse(ProfileYaml.serialize(declared)).document)
        assertEquals("AUTO", reparsed.hardware.ezspMode)
        assertEquals(declared, reparsed)
        assertFalse(DataDeviceProfile(reparsed, productVersion = "", revision = "stored", trustedBundledContent = false).hasZigbeeRadio)

        val bad = bundledById.getValue("tpa10").document.let {
            it.copy(hardware = it.hardware.copy(ezspMode = "9600_NONE"))
        }
        assertTrue(
            ProfileValidator.validate(bad, CORE_VERSION, bundled = false)
                .any { it.path == "hardware.ezsp_mode" && it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    @Test fun bundledCatalogHasUniqueIdsRawHashesAndExactlyOneGenericFallback() {
        assertTrue("no bundled profiles found", bundled.isNotEmpty())

        val ids = bundled.map { it.document.id }
        val hashes = bundled.map { it.rawSha256 }
        assertEquals("bundled profile catalog changed", EXPECTED_BUNDLED_IDS, ids.toSet())
        val rawEntries = BundledProfileFixtures.assetsDirectory.walkTopDown()
            .filter { it.isFile }
            .map { it.relativeTo(BundledProfileFixtures.assetsDirectory).invariantSeparatorsPath }
            .sorted()
            .toList()
        assertEquals(
            "bundled profile directory must contain only flat .yaml profiles matching the golden",
            EXPECTED_BUNDLED_SHA256.keys.sorted(),
            rawEntries,
        )
        assertEquals(
            "bundled profile bytes changed without updating the migration golden",
            EXPECTED_BUNDLED_SHA256,
            bundled.associate { it.file.name to it.rawSha256 },
        )
        assertEquals("duplicate bundled profile ids", ids.size, ids.toSet().size)
        assertEquals("duplicate bundled YAML content", hashes.size, hashes.toSet().size)
        assertTrue(hashes.all { it.matches(Regex("[0-9a-f]{64}")) })
        bundled.forEach { source ->
            assertEquals("${source.file.path} filename/id mismatch", source.file.nameWithoutExtension, source.document.id)
        }

        val fallback = bundled.single { it.document.match.fallback }
        assertEquals("generic", fallback.document.id)
        assertTrue("fallback must not carry match branches", fallback.document.match.any.isEmpty())
        assertTrue(bundled.filterNot { it === fallback }.all { it.document.match.any.isNotEmpty() })
    }

    @Test fun bundledSocFactsDistinguishCoreClassesWithoutRuntimeGuessing() {
        fun soc(id: String) = requireNotNull(bundledById.getValue(id).document.soc)

        assertEquals("Rockchip RK3326 · 4× Arm Cortex-A35 · introduced 2018", soc("nspanel-pro").displayText())
        assertEquals("Rockchip RK3566 · 4× Arm Cortex-A55 · introduced 2020", soc("tpa10").displayText())
        assertEquals(
            "Rockchip RK3576 · 4× Arm Cortex-A72 + 4× Arm Cortex-A53 · introduced 2024",
            soc("wf1589t").displayText(),
        )
        assertTrue(bundledById.getValue("generic").document.soc == null)
        assertTrue(
            "aggregate legacy Shelly profile must not project the original model's SoC onto X2",
            bundledById.getValue("shelly-wall-display").document.soc == null,
        )
        assertTrue(
            "aggregate modern Shelly profile must not project one model's SoC onto other variants",
            bundledById.getValue("shelly-wall-display-v2").document.soc == null,
        )
        bundled.filter { it.document.soc != null }.forEach { source ->
            assertTrue("${source.document.id} did not declare a profile reference", source.document.metadata.source != null)
        }
    }

    @Test fun bundledProfilesUsingNewSchemaFieldsRequireTheRc1Core() {
        val featureBearing = bundled.filter {
            it.document.soc != null || it.document.metadata.links.isNotEmpty()
        }

        assertEquals(
            EXPECTED_BUNDLED_IDS - setOf(
                "generic",
                "meta-portal",
                "meta-portal-10-gen2",
                "meta-portal-go",
                "shelly-wall-display",
                "shelly-wall-display-d1",
                "shelly-wall-display-u1",
                "shelly-wall-display-v2",
                "shelly-wall-display-x1",
                "shelly-wall-display-x1i",
                "shelly-wall-display-x2",
                "shelly-wall-display-xl",
            ),
            featureBearing.map { it.document.id }.toSet(),
        )
        featureBearing.forEach { source ->
            assertEquals(
                "${source.document.id} uses schema fields introduced in rc1/rc2",
                when {
                    source.document.provisioning.software.webView?.launchOptions != null ||
                        source.document.input.relayInputs.isNotEmpty() ||
                        source.document.hardware.cameraOwnLight -> "1.1.0-rc2"
                    source.document.provisioning.software.webView?.let {
                        it.abis.isNotEmpty() || it.providers.isNotEmpty() || it.maxMajor != null
                    } == true || source.document.hardware.ezspMode != null ||
                        source.document.provisioning.software.renderers.isNotEmpty() ||
                        source.document.match.any.any { group ->
                            group.all.any { it.field in setOf(ProfileFact.BOARD, ProfileFact.PRODUCT) }
                        } -> "1.1.0-rc1"
                    source.document.logging.knownNoise.isNotEmpty() ||
                        source.document.hardware.relayCount != null ||
                        source.document.match.any.any { group ->
                            group.all.any { it.field in setOf(ProfileFact.SMATEK_SHOW_NAVIGATIONBAR, ProfileFact.BUILD_DISPLAY) }
                        } -> "1.0.0"
                    source.document.platform.vendorMdns.isNotEmpty() -> "1.0.0-preview1"
                    source.document.display.geometry.isEmpty() -> "0.9.5-rc1"
                    else -> "0.9.8-rc2"
                },
                source.document.requires.minCoreVersion,
            )
        }
    }

    @Test fun aggregateShellyProfilesDoNotClaimUntestedModelSpecificFacts() {
        val legacy = bundledById.getValue("shelly-wall-display").document
        val modern = bundledById.getValue("shelly-wall-display-v2").document

        assertTrue(legacy.metadata.testedFirmware.isEmpty())
        assertTrue(modern.metadata.testedFirmware.isEmpty())
        assertNull(legacy.soc)
        assertNull(modern.soc)
        assertNull(modern.sensors.proximityTechnology)
        assertEquals("Ambient light", legacy.sensors.lightTechnology)
        assertEquals("Ambient light", modern.sensors.lightTechnology)
        // Unit-level X2i facts stay on the X2i: no microphone, density, geometry or local wake.
        assertNull(modern.hardware.microphoneDeclared)
        assertNull(modern.hardware.localWake)
        assertNull(modern.provisioning.display.density)
        assertTrue(modern.display.geometry.isEmpty())
    }

    /** The modern aggregate shares the X2i's Stargate firmware line, so it carries the firmware-level findings. */
    @Test fun modernShellyProfileCarriesTheStargateFirmwareFindings() {
        val modern = bundledById.getValue("shelly-wall-display-v2").profile()
        assertEquals(io.panelassistant.android.device.ScreenOff.VENDOR_RPC, modern.screenOff)
        assertTrue("vendor-rpc needs its driver", "screen.vendor-rpc" in modern.document.requires.drivers)
        assertFalse("the firmware ignores the Recents key", modern.hasRecents)
        assertEquals(setOf("cloud.shelly.stargate"), modern.vendorHomePackages)
    }

    @Test fun localWakeIsThreeStateAndDeclaredOnlyWhereMeasured() {
        val descriptor = ProfileMetadata.schema.fields.singleOrNull { it.path == "hardware.local_wake" }
        assertNotNull("hardware.local_wake must be described to the profile editor", descriptor)
        assertFalse(descriptor!!.required)
        assertEquals(listOf("touch", "proximity", "button"), descriptor.enumValues)

        assertNull(bundledById.getValue("generic").profile().localWake)

        // Undeclared and "Home Assistant only" are different declarations and both survive a round trip.
        val generic = bundledById.getValue("generic").document
        for (declaration in listOf(null, emptyList(), listOf("button"), listOf("touch", "proximity"))) {
            val document = generic.copy(hardware = generic.hardware.copy(localWake = declaration))
            val parsed = ProfileYaml.parse(ProfileYaml.serialize(document))
            assertEquals("$declaration", emptyList<ProfileIssue>(), parsed.issues)
            assertEquals("$declaration", declaration, parsed.document!!.hardware.localWake)
            assertTrue(ProfileValidator.validate(parsed.document!!, CORE_VERSION, bundled = false).none { it.path.startsWith("hardware.local_wake") })
            assertEquals(
                declaration?.map { io.panelassistant.android.device.LocalWake.ofYaml(it) }?.toSet(),
                DataDeviceProfile(parsed.document!!, "", "test", trustedBundledContent = true).localWake,
            )
        }
        for (bad in listOf(listOf("wave"), listOf("touch", "touch"))) {
            val document = generic.copy(hardware = generic.hardware.copy(localWake = bad))
            assertTrue(
                "$bad must be refused",
                ProfileValidator.validate(document, CORE_VERSION, bundled = false).any { it.path.startsWith("hardware.local_wake[") },
            )
        }
    }

    /** The vendor's own announcement, as Panel Assistant's zeroconf matcher mirrors it, survives a round trip. */
    @Test fun vendorMdnsNamesRoundTripAndRefuseMalformedEntries() {
        assertEquals(listOf("ShellyWallDisplay-*._shelly._tcp"), bundledById.getValue("shelly-wall-display-x2i").document.platform.vendorMdns)
        val generic = bundledById.getValue("generic").document
        assertTrue(generic.platform.vendorMdns.isEmpty())
        val declared = generic.copy(platform = generic.platform.copy(vendorMdns = listOf("Vendor-*._vendor._tcp", "panel._http._tcp")))
        val parsed = ProfileYaml.parse(ProfileYaml.serialize(declared))
        assertEquals(emptyList<ProfileIssue>(), parsed.issues)
        assertEquals(declared.platform.vendorMdns, parsed.document!!.platform.vendorMdns)
        assertTrue(ProfileValidator.validate(parsed.document!!, CORE_VERSION, bundled = false).none { it.path.startsWith("platform.vendor_mdns") })
        for (bad in listOf(listOf("Vendor-*"), listOf("Vendor-*._vendor._tcp.local."), listOf("a._b._tcp", "a._b._tcp"))) {
            val document = generic.copy(platform = generic.platform.copy(vendorMdns = bad))
            assertTrue("$bad must be refused", ProfileValidator.validate(document, CORE_VERSION, bundled = false).any { it.path.startsWith("platform.vendor_mdns[") })
        }
    }

    /** Density 216 at zoom 100 renders as the factory 240 did at the 90 % zoom chosen on the bench unit. */
    @Test fun x2iDeclaresItsWakeSourcesSizingAndGlass() {
        val x2i = bundledById.getValue("shelly-wall-display-x2i").profile()
        // Measured on the bench unit: any touch wakes it from full-off, a wave once proximity is calibrated.
        assertEquals(listOf("touch", "proximity"), x2i.document.hardware.localWake)
        assertEquals(
            setOf(io.panelassistant.android.device.LocalWake.TOUCH, io.panelassistant.android.device.LocalWake.PROXIMITY),
            x2i.localWake,
        )
        assertEquals(216, x2i.recommendedDensity)
        assertEquals(1.0f, x2i.recommendedFontScale)
        val geometry = requireNotNull(x2i.displayGeometry(720, 1440))
        assertEquals(240, geometry.factoryBaseDpi)
        val physical = requireNotNull(geometry.physical)
        assertEquals(231.6, physical.ppi, 0.1)
        assertEquals(DisplayGeometryEvidence.SPECIFICATION, physical.evidence)
    }

    /** The vendor-rpc route reaches the vendor only at the declared service port, so it cannot be declared without one. */
    @Test fun vendorRpcScreenOffNeedsAVendorServicePort() {
        val x2i = bundledById.getValue("shelly-wall-display-x2i").document
        assertEquals(io.panelassistant.android.device.ScreenOff.VENDOR_RPC, bundledById.getValue("shelly-wall-display-x2i").profile().screenOff)
        assertTrue(ProfileValidator.validate(x2i, CORE_VERSION, bundled = false).none { it.path == "hardware.screen_off" })
        val portless = x2i.copy(platform = x2i.platform.copy(launcher = x2i.platform.launcher.copy(vendorService = null)))
        assertTrue(
            ProfileValidator.validate(portless, CORE_VERSION, bundled = false)
                .any { it.path == "hardware.screen_off" && it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    @Test fun theX2iDeclaresNoPhysicalKeysAndTheFieldRoundTrips() {
        assertNotNull(ProfileMetadata.schema.fields.singleOrNull { it.path == "input.has_physical_buttons" })
        assertEquals(io.panelassistant.android.device.PanelButtonKeys.NONE, bundledById.getValue("shelly-wall-display-x2i").profile().buttonKeys())
        assertEquals(io.panelassistant.android.device.PanelButtonKeys.UNKNOWN, bundledById.getValue("generic").profile().buttonKeys())
        val generic = bundledById.getValue("generic").document
        for (declared in listOf(null, false, true)) {
            val doc = generic.copy(input = generic.input.copy(hasPhysicalButtons = declared))
            val parsed = ProfileYaml.parse(ProfileYaml.serialize(doc))
            assertEquals("$declared", emptyList<ProfileIssue>(), parsed.issues)
            assertEquals("$declared", declared, parsed.document!!.input.hasPhysicalButtons)
        }
    }

    @Test fun vendorServiceRoundTripsValidatesAndIsDeclaredForStargate() {
        for (path in listOf("platform.launcher.vendor_service", "platform.launcher.vendor_service.activity", "platform.launcher.vendor_service.port")) {
            assertNotNull("$path must be described to the profile editor", ProfileMetadata.schema.fields.singleOrNull { it.path == path })
        }
        assertNull(bundledById.getValue("generic").profile().vendorService)
        val stargate = io.panelassistant.android.device.VendorService("cloud.shelly.stargate", "cloud.shelly.stargate.activities.MainActivity", 8021)
        for (id in listOf("shelly-wall-display-x2i", "shelly-wall-display-v2")) {
            assertEquals(id, stargate, bundledById.getValue(id).profile().vendorService)
        }

        val generic = bundledById.getValue("generic").document
        fun with(service: ProfileVendorService?) =
            generic.copy(platform = generic.platform.copy(launcher = generic.platform.launcher.copy(vendorService = service)))
        // A vendor service survives a round trip with or without vendor home packages beside it.
        for (service in listOf(null, ProfileVendorService("a.b/.Main", 1), ProfileVendorService("a.b/c.d.Main", 65535))) {
            val parsed = ProfileYaml.parse(ProfileYaml.serialize(with(service)))
            assertEquals("$service", emptyList<ProfileIssue>(), parsed.issues)
            assertEquals("$service", service, parsed.document!!.platform.launcher.vendorService)
            assertTrue(ProfileValidator.validate(parsed.document!!, CORE_VERSION, bundled = false).none { it.path.startsWith("platform.launcher.vendor_service") })
        }
        assertEquals(
            io.panelassistant.android.device.VendorService("a.b", "c.d.Main", 9),
            DataDeviceProfile(with(ProfileVendorService("a.b/c.d.Main", 9)), "", "test", trustedBundledContent = true).vendorService,
        )
        for ((bad, path) in listOf(
            ProfileVendorService("a.b.Main", 80) to "platform.launcher.vendor_service.activity",
            ProfileVendorService("a.b/", 80) to "platform.launcher.vendor_service.activity",
            ProfileVendorService("ab/.Main", 80) to "platform.launcher.vendor_service.activity",
            ProfileVendorService("a.b/.Main", 0) to "platform.launcher.vendor_service.port",
            ProfileVendorService("a.b/.Main", 65536) to "platform.launcher.vendor_service.port",
        )) {
            assertTrue("$bad must be refused at $path", ProfileValidator.validate(with(bad), CORE_VERSION, bundled = false).any { it.path == path })
        }
        // Unknown keys inside the map are refused by the parser, as everywhere else.
        val yaml = ProfileYaml.serialize(with(ProfileVendorService("a.b/.Main", 80))).replace("      port: 80", "      port: 80\n      extra: 1")
        assertTrue(ProfileYaml.parse(yaml).issues.any { it.path == "platform.launcher.vendor_service.extra" })
    }

    @Test fun resolverReturnsDataBackedProfilesWithTheExactRawYamlRevision() {
        resolutionMatrix().forEach { fixture ->
            val resolved = resolve(fixture.facts)
            val source = bundledById.getValue(fixture.expectedId)

            assertEquals("${fixture.label}: selected id", fixture.expectedId, resolved.profile.id)
            assertTrue("${fixture.label}: runtime profile was not YAML-backed", resolved.profile is DataDeviceProfile)
            assertEquals("${fixture.label}: runtime revision", source.rawSha256, resolved.profile.revision)
            assertEquals("${fixture.label}: summary revision", source.rawSha256, resolved.summary.ref.revision)
            assertEquals("${fixture.label}: parsed document", source.document, (resolved.profile as DataDeviceProfile).document)
        }
    }

    @Test fun everyBundledMatcherValueHasAResolverWitnessOwnedByItsProfileOrAnExplicitCollision() {
        val exercisedCollisions = mutableSetOf<BranchWitnessKey>()
        var negativeOperatorWitnesses = 0
        bundled.filterNot { it.document.match.fallback }.forEach { source ->
            source.document.match.any.forEachIndexed { index, group ->
                branchWitnesses(group).forEach { witness ->
                    val key = BranchWitnessKey(
                        profileId = source.document.id,
                        groupIndex = index,
                        predicateIndex = witness.predicateIndex,
                        value = witness.value,
                    )
                    val expectedId = BRANCH_WITNESS_COLLISIONS[key] ?: source.document.id
                    if (key in BRANCH_WITNESS_COLLISIONS) exercisedCollisions += key
                    assertTrue("$key did not satisfy its source profile for ${witness.facts}", source.document.matches(witness.facts))

                    val resolved = resolve(witness.facts)
                    assertEquals("$key for ${witness.facts}", expectedId, resolved.profile.id)
                    assertEquals(bundledById.getValue(expectedId).rawSha256, resolved.profile.revision)

                    val predicate = group.all[witness.predicateIndex]
                    operatorNearMiss(predicate, witness.value, witness.facts)?.let { nearMiss ->
                        negativeOperatorWitnesses++
                        val isolatedBranch = source.document.copy(
                            match = source.document.match.copy(any = listOf(group)),
                        )
                        assertFalse(
                            "$key ${predicate.op} accepted its operator near-miss $nearMiss",
                            isolatedBranch.matches(nearMiss),
                        )
                    }
                }
            }
        }
        assertEquals("stale or unexercised matcher collision exceptions", BRANCH_WITNESS_COLLISIONS.keys, exercisedCollisions)
        assertTrue("catalog no longer exercises equality/starts-with negative witnesses", negativeOperatorWitnesses > 0)
    }

    @Test fun publicAuthoringExamplesValidateAsImportedProfiles() {
        val examplesDir = listOf(
            File("docs/profiles/examples"),
            File("../docs/profiles/examples"),
        ).firstOrNull(File::isDirectory) ?: error("Public profile examples directory not found")
        val examples = examplesDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension.lowercase() in setOf("yaml", "yml") }
        assertTrue("no public YAML examples found", examples.isNotEmpty())
        examples.forEach { example ->
            val parsed = ProfileYaml.parse(example.readText())
            assertNotNull("${example.name} did not parse: ${parsed.issues}", parsed.document)
            val issues = parsed.issues + ProfileValidator.validate(parsed.document!!, CORE_VERSION, bundled = false)
            assertTrue("${example.name} has schema/driver issues: $issues", issues.isEmpty())
        }
    }

    @Test fun unofficialCatalogIsValidDisjointAndAbsentFromApkAssets() {
        val directory = BundledProfileFixtures.unofficialDirectory
        assertNotNull("docs/profiles/unofficial is missing", directory)

        val unofficial = BundledProfileFixtures.unofficial
        assertTrue("unofficial profile catalog is empty", unofficial.isNotEmpty())
        assertTrue("unofficial profiles cannot be fallbacks", unofficial.none { it.document.match.fallback })

        val bundledIds = bundled.mapTo(mutableSetOf()) { it.document.id }
        val unofficialIds = unofficial.mapTo(mutableSetOf()) { it.document.id }
        assertEquals("unofficial profile catalog changed", EXPECTED_UNOFFICIAL_IDS, unofficialIds)
        assertEquals(
            "unofficial profile bytes changed without updating the reviewed catalog golden",
            EXPECTED_UNOFFICIAL_SHA256,
            unofficial.associate { it.file.name to it.rawSha256 },
        )
        assertEquals("duplicate unofficial profile ids", unofficial.size, unofficialIds.size)
        assertTrue("profile ids occur in both catalogs: ${bundledIds intersect unofficialIds}", bundledIds.intersect(unofficialIds).isEmpty())

        val assetNames = bundled.mapTo(mutableSetOf()) { it.file.name }
        val unofficialNames = unofficial.mapTo(mutableSetOf()) { it.file.name }
        assertEquals("unofficial profile filenames changed", EXPECTED_UNOFFICIAL_FILENAMES, unofficialNames)
        assertTrue("unofficial filenames occur in APK assets: ${assetNames intersect unofficialNames}", assetNames.intersect(unofficialNames).isEmpty())

        val assetHashes = bundled.mapTo(mutableSetOf()) { it.rawSha256 }
        val unofficialHashes = unofficial.mapTo(mutableSetOf()) { it.rawSha256 }
        assertEquals("duplicate unofficial YAML content", unofficial.size, unofficialHashes.size)
        assertTrue("unofficial YAML bytes occur in APK assets", assetHashes.intersect(unofficialHashes).isEmpty())
    }

    @Test fun unofficialEchoMatcherRequiresTheObservedCompoundIdentity() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.cronos-lineageos18"
        }.document
        val exactDisplay = DeviceFacts(
            model = "amzn echo show 5 (2nd generation)",
            device = "cronos",
            productVersion = "",
            buildDisplay = "lineage_cronos-userdebug 11 RQ3A.211001.001 eng.test test-keys",
            systemDevice = "cronos",
        )
        val exactLineageProp = DeviceFacts(
            model = "Echo Show 5 (2nd Generation)",
            device = "cronos",
            productVersion = "",
            buildDisplay = "RQ3A.211001.001",
            lineageDevice = "cronos",
            systemDevice = "cronos",
        )

        assertTrue("LineageOS build_display identity must match", candidate.matches(exactDisplay))
        assertTrue("LineageOS lineage_device identity must match", candidate.matches(exactLineageProp))
        assertFalse(
            "stock Fire OS without ro.product.system.device must not match",
            candidate.matches(exactDisplay.copy(systemDevice = "", buildDisplay = "NS65751/8851", lineageDevice = "")),
        )
        assertFalse(
            "stock Fire OS with ro.product.system.device alone must not match",
            candidate.matches(exactDisplay.copy(buildDisplay = "PS8123/1234", lineageDevice = "")),
        )
        assertFalse("lineage build without cronos system_device must not match", candidate.matches(exactDisplay.copy(systemDevice = "unrelated")))

        assertEquals(2, candidate.match.any.size)
        assertEquals(
            setOf(
                setOf(
                    ProfilePredicate(ProfileFact.SYSTEM_DEVICE, ProfileMatchOp.EQUALS, listOf("cronos")),
                    ProfilePredicate(ProfileFact.BUILD_DISPLAY, ProfileMatchOp.STARTS_WITH, listOf("lineage_cronos")),
                ),
                setOf(
                    ProfilePredicate(ProfileFact.SYSTEM_DEVICE, ProfileMatchOp.EQUALS, listOf("cronos")),
                    ProfilePredicate(ProfileFact.LINEAGE_DEVICE, ProfileMatchOp.EQUALS, listOf("cronos")),
                ),
            ),
            candidate.match.any.map { it.all.toSet() }.toSet(),
        )
    }

    @Test fun unofficialThinkSmartMatcherRequiresTheObservedCompoundIdentity() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.lenovo-thinksmart-view-lineageos"
        }.document
        val exact = DeviceFacts(
            model = "lenovo starview",
            device = "starfire",
            productVersion = "",
            lineageDevice = "starfire",
        )

        assertTrue("observed compound LineageOS identity no longer matches", candidate.matches(exact))
        assertFalse("stock Lenovo firmware without ro.lineage.device must not match", candidate.matches(exact.copy(lineageDevice = "")))
        assertFalse("model-only identity must not match", candidate.matches(exact.copy(device = "unrelated")))
        assertFalse("device-only identity must not match", candidate.matches(exact.copy(model = "unrelated")))

        val branch = candidate.match.any.single()
        assertEquals(
            setOf(
                ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.EQUALS, listOf("lenovo starview")),
                ProfilePredicate(ProfileFact.DEVICE, ProfileMatchOp.EQUALS, listOf("starfire")),
                ProfilePredicate(ProfileFact.LINEAGE_DEVICE, ProfileMatchOp.EQUALS, listOf("starfire")),
            ),
            branch.all.toSet(),
        )
        assertEquals("compound matcher must not contain duplicate predicates", 3, branch.all.size)
    }

    @Test fun unofficialThinkSmartSelectsProvenSleepAndConservativeHardware() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.lenovo-thinksmart-view-lineageos"
        }.document

        assertEquals("1.1.0-rc1", candidate.requires.minCoreVersion)
        assertEquals(setOf("access.android-su", "screen.keyevent", "sensor.android", "update.webview"), candidate.requires.drivers)
        assertEquals("android", candidate.platform.suForm)
        assertTrue("the contributor proved app-accessible su", candidate.platform.appCanSu)
        assertEquals("the contributor explicitly declares no native navigation bar", false, candidate.platform.hasNativeNavbar)
        assertEquals("keyevent", candidate.hardware.screenOff)
        assertEquals(listOf("button"), candidate.hardware.localWake)
        assertEquals("none", candidate.hardware.led.mechanism)
        assertFalse("no panel button backlight was reported", candidate.hardware.hasButtonBacklight)
        assertNull("the community firmware camera path is undeclared, so Android decides", candidate.hardware.cameraDeclared)
        assertNull("the community firmware microphone path has not been proved, so the panel checks it", candidate.hardware.microphoneDeclared)
        assertEquals("Android proximity sensor", candidate.sensors.proximityTechnology)
        assertEquals("Ambient light", candidate.sensors.lightTechnology)
        assertFalse("the panel uses ordinary Android sensors rather than CHT8305", candidate.sensors.cht8305)
        assertTrue("standard Android volume keys must not be grabbed through evdev", candidate.input.evdevButtons.isEmpty())
        assertEquals(listOf("selinux-permissive"), candidate.logging.knownNoise)
        val geometry = requireNotNull(BundledProfileFixtures.unofficialById.getValue(candidate.id).profile().displayGeometry(1280, 800))
        assertEquals(260, geometry.factoryBaseDpi)
        assertEquals(8.0, requireNotNull(geometry.physical).diagonalInches, 0.01)
        assertFalse("a community profile must remain import-only", candidate.match.fallback)
        assertEquals(
            listOf("lineage_starfire-userdebug 8.1.0 OPM7.181205.001 d41d2fdda0; Home Assistant dim, screen-off and wake confirmed"),
            candidate.metadata.testedFirmware,
        )
        assertNull("no CPU governor policy was proved", candidate.cpu.governors)
        val soc = requireNotNull(candidate.soc)
        assertEquals("Qualcomm Snapdragon 624", soc.model)
        assertNull("the product source does not establish an introduction year", soc.introducedYear)
        assertEquals(listOf(ProfileCpuCoreCluster("Arm Cortex-A53", 8)), soc.cpuCores)
        assertEquals(
            ProfileWebViewProvisioning(
                artifact = null,
                abis = listOf("armeabi-v7a"),
                providers = listOf("com.android.webview"),
                maxMajor = 138,
            ),
            candidate.provisioning.software.webView,
        )
        assertTrue("unverified vendor package changes must stay empty", candidate.provisioning.packages.isEmpty())
        assertTrue("unverified provisioning recipes must stay empty", candidate.provisioning.recipes.isEmpty())
    }

    @Test fun unofficialYcSm55pMatcherRequiresTheObservedCompoundIdentity() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.sunworld-yc-sm55p-p76s01"
        }.document
        val exact = DeviceFacts(
            model = "rk3576s_u",
            device = "rk3576s_u",
            productVersion = "1.0.0",
        )

        assertTrue("observed compound identity no longer matches", candidate.matches(exact))
        assertFalse("model-only identity must not match", candidate.matches(exact.copy(device = "unrelated")))
        assertFalse("device-only identity must not match", candidate.matches(exact.copy(model = "unrelated")))
        assertFalse(
            "product version is part of the deliberate import check",
            candidate.matches(exact.copy(productVersion = "2.0.0")),
        )

        val branch = candidate.match.any.single()
        assertEquals(
            setOf(
                ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.EQUALS, listOf("rk3576s_u")),
                ProfilePredicate(ProfileFact.DEVICE, ProfileMatchOp.EQUALS, listOf("rk3576s_u")),
                ProfilePredicate(ProfileFact.PRODUCT_VERSION, ProfileMatchOp.EQUALS, listOf("1.0.0")),
            ),
            branch.all.toSet(),
        )
        assertEquals("compound matcher must not contain duplicate predicates", 3, branch.all.size)
    }

    @Test fun unofficialYcSm55pKeepsUnverifiedHardwareConservative() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.sunworld-yc-sm55p-p76s01"
        }.document

        assertEquals("1.1.0-rc1", candidate.requires.minCoreVersion)
        assertEquals(setOf("access.android-su", "screen.brightness-zero", "update.webview"), candidate.requires.drivers)
        assertEquals("android", candidate.platform.suForm)
        assertTrue("the contributor's Magisk environment is app-accessible", candidate.platform.appCanSu)
        assertEquals("brightness-zero", candidate.hardware.screenOff)
        assertEquals("none", candidate.hardware.led.mechanism)
        assertFalse("the product has no panel backlight button", candidate.hardware.hasButtonBacklight)
        assertNull("the reporter's panel has no camera to enumerate, so the profile claims nothing", candidate.hardware.cameraDeclared)
        assertNull("the audio capture chain has not been proved, so the panel checks it", candidate.hardware.microphoneDeclared)
        assertNull("the firmware node does not prove a fitted proximity sensor", candidate.sensors.proximityTechnology)
        assertNull("the firmware node does not prove a usable ambient sensor", candidate.sensors.lightTechnology)
        assertFalse("AHT20 is not declared until the physical part is proved", candidate.sensors.cht8305)
        assertTrue("standard Android keys must not be grabbed through evdev", candidate.input.evdevButtons.isEmpty())
        assertNull("the firmware panel dimensions are not trusted as a retail measurement", candidate.display.physicalPpi)
        assertFalse("a community profile must remain import-only", candidate.match.fallback)
        assertEquals(emptyList<String>(), candidate.metadata.testedFirmware)
        assertEquals(
            mapOf("Performance" to "performance", "Efficiency" to "powersave", "Auto" to "schedutil"),
            candidate.cpu.governors,
        )
        val soc = requireNotNull(candidate.soc)
        assertEquals("Rockchip RK3576S", soc.model)
        assertEquals(2024, soc.introducedYear)
        assertEquals(
            listOf(
                ProfileCpuCoreCluster("Arm Cortex-A72", 4),
                ProfileCpuCoreCluster("Arm Cortex-A53", 4),
            ),
            soc.cpuCores,
        )
        assertTrue("unverified vendor package changes must stay empty", candidate.provisioning.packages.isEmpty())
        assertTrue("unverified provisioning recipes must stay empty", candidate.provisioning.recipes.isEmpty())
    }

    /**
     * The Pi 4 matcher is deliberately looser than the Echo's exact-equals pair, because the board model
     * carries a hardware revision suffix that varies per unit. It still has to stay compound: `rpi4` alone
     * is shared with the Pi 400 and CM4, so device-only must never be enough. The model substring is
     * chosen to survive either reading of the vendor's manufacturer/model split, which is why it does not
     * begin with "pi".
     */
    @Test fun unofficialRpi4MatcherRequiresTheObservedCompoundIdentity() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.rpi4-konstakang-lineageos"
        }.document
        val exact = DeviceFacts(model = "pi 4 model b rev 1.4", device = "rpi4", productVersion = "")

        assertTrue("observed compound identity no longer matches", candidate.matches(exact))
        assertTrue(
            "the profile must match whichever way the vendor splits manufacturer and model",
            candidate.matches(exact.copy(model = "raspberry pi 4 model b rev 1.4")) &&
                candidate.matches(exact.copy(model = "4 model b rev 1.4")),
        )
        assertTrue("hardware revisions must not need a new profile", candidate.matches(exact.copy(model = "pi 4 model b rev 1.2")))
        assertFalse("device-only identity must not match", candidate.matches(exact.copy(model = "unrelated")))
        assertFalse("model-only identity must not match", candidate.matches(exact.copy(device = "unrelated")))
        assertFalse("the pi 400 shares the board codename", candidate.matches(exact.copy(model = "pi 400 rev 1.1")))
        assertFalse("the compute module 4 shares the board codename", candidate.matches(exact.copy(model = "compute module 4 rev 1.1")))
        assertFalse("the pi 5 is out of scope", candidate.matches(DeviceFacts("pi 5 model b rev 1.0", "rpi5", "")))

        val branch = candidate.match.any.single()
        assertEquals(
            setOf(
                ProfilePredicate(ProfileFact.DEVICE, ProfileMatchOp.EQUALS, listOf("rpi4")),
                ProfilePredicate(ProfileFact.MODEL, ProfileMatchOp.CONTAINS, listOf("4 model b")),
            ),
            branch.all.toSet(),
        )
        assertEquals("compound matcher must not contain duplicate predicates", 2, branch.all.size)
    }

    /**
     * The one declared behaviour this profile exists for. A backlight-less board cannot reach a real
     * screen-off any other way, and the route is a declaration rather than a probe because local touch
     * wake is a property of the owner's touchscreen.
     */
    @Test fun unofficialRpi4SelectsTheKeyeventScreenRouteAndNoPrivilegedHardware() {
        val candidate = BundledProfileFixtures.unofficial.single {
            it.document.id == "community.rpi4-konstakang-lineageos"
        }.document

        assertEquals("keyevent", candidate.hardware.screenOff)
        assertTrue("the keyevent driver must be declared", "screen.keyevent" in candidate.requires.drivers)
        assertEquals(setOf("access.android-su", "screen.keyevent"), candidate.requires.drivers)
        assertEquals("none", candidate.hardware.led.mechanism)
        assertFalse("no button backlight was reported", candidate.hardware.hasButtonBacklight)
        assertNull("no relay hardware was reported", candidate.hardware.relayBase)
        assertNull("no zigbee radio was reported", candidate.hardware.zigbeeGatewayDir)
        assertFalse("no room-climate sensor was reported", candidate.sensors.cht8305)
        assertNull("no proximity sensor was reported", candidate.sensors.proximityTechnology)
        assertNull("no ambient-light sensor was reported", candidate.sensors.lightTechnology)
        assertTrue("the touchscreen must never be grabbed", candidate.input.evdevButtons.isEmpty())
        assertNull("the attached display is owner-supplied, so density must not be recommended", candidate.provisioning.display.density)
        assertNull("the attached display is owner-supplied, so its ppi is unknowable", candidate.display.physicalPpi)
        assertNull("an unverified navigation bar remains probeable", candidate.platform.hasNativeNavbar)
    }

    @Test fun actualUnofficialYamlIsInertUntilMatchingExplicitActivationAndCanRollback() {
        BundledProfileFixtures.unofficial.forEach { candidate ->
            val matchingFacts = witness(candidate.document.match.any.maxBy { it.priority })

            withRegistry(matchingFacts) { registry ->
                val previous = registry.resolveForStartup().summary.ref
                val preview = registry.preview(candidate.rawYaml)
                assertTrue("${candidate.file.path}: ${preview.issues}", preview.compatible)
                val summary = requireNotNull(preview.summary)
                assertTrue(candidate.file.path, summary.matchesThisDevice)
                assertEquals(candidate.file.path, candidate.rawSha256, preview.contentSha256)
                val ref = summary.ref
                assertEquals(candidate.file.path, candidate.rawSha256, ref.revision)
                assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

                assertEquals(ProfileSelection.Auto, registry.status().selection)
                assertNotEquals("${candidate.file.path} auto-activated from its fingerprint", ref, registry.resolveForStartup().summary.ref)

                val selected = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)
                assertTrue("${candidate.file.path}: $selected", selected is ProfileMutation.Success && selected.restartRequired)
                val applying = registry.resolveForStartup()
                assertEquals(candidate.file.path, ref, applying.summary.ref)
                assertTrue(candidate.file.path, applying.profile is DataDeviceProfile)
                assertEquals(candidate.file.path, candidate.rawSha256, applying.profile.revision)
                assertEquals(candidate.file.path, candidate.document, (applying.profile as DataDeviceProfile).document)
                assertTrue(candidate.file.path, registry.markActivationHealthy(requireNotNull(applying.activationGeneration)))
                assertEquals(candidate.file.path, ref, registry.status().active?.ref)

                val rollback = registry.rollbackToLastKnownGood(registry.status().catalogRevision)
                assertTrue("${candidate.file.path}: $rollback", rollback is ProfileMutation.Success && rollback.restartRequired)
                val restored = registry.resolveForStartup()
                assertEquals(candidate.file.path, previous, restored.summary.ref)
                assertTrue(candidate.file.path, registry.markActivationHealthy(requireNotNull(restored.activationGeneration)))
            }

            withRegistry(mismatchFacts(candidate.document)) { registry ->
                val preview = registry.preview(candidate.rawYaml)
                val summary = requireNotNull(preview.summary)
                assertFalse(candidate.file.path, summary.matchesThisDevice)
                val ref = summary.ref
                assertTrue(registry.importProfile(candidate.rawYaml, requireNotNull(preview.previewToken)) is ProfileMutation.Success)

                val selected = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)

                assertTrue("${candidate.file.path}: $selected", selected is ProfileMutation.Rejected)
                assertTrue((selected as ProfileMutation.Rejected).issues.any { it.path == "selection.match" })
                assertEquals(ProfileSelection.Auto, registry.status().selection)
                assertFalse(registry.status().activation.phase == ProfileActivationPhase.PENDING)
            }
        }
    }

    @Test fun namedModelAndDensityStrategiesAreExecutedByTheYamlAdapter() {
        val strategies = bundled.filter { it.document.identity.modelLabelStrategy != "display-name" }
        assertTrue("catalog no longer exercises a named model/density strategy", strategies.isNotEmpty())
        strategies.forEach { source ->
            assertEquals("nspanel-product-version", source.document.identity.modelLabelStrategy)
            val compact = source.profile("s6_android_2.9.9")
            val wide = source.profile("NSPanel120P_3.5.0")
            assertEquals("NSPanel 86P · fw 2.9.9", compact.panelModelLabel("s6_android_2.9.9"))
            assertEquals(160, compact.recommendedDensity)
            assertEquals("NSPanel 120P · fw 3.5.0", wide.panelModelLabel("NSPanel120P_3.5.0"))
            assertEquals(250, wide.recommendedDensity)
            assertEquals(source.document.displayName, source.profile("unrelated").panelModelLabel("unrelated"))
        }
    }

    @Test fun metaPortalMatchersExcludeHeadlessPortalTvRipley() {
        val portalProfiles = listOf(
            bundledById.getValue("meta-portal").document,
            bundledById.getValue("meta-portal-10-gen2").document,
            bundledById.getValue("meta-portal-plus-gen1").document,
            bundledById.getValue("meta-portal-10-gen1").document,
        )
        // Portal TV (ro.product.device=ripley) is a headless HDMI camera bar with no screen or touch;
        // none of the touchscreen Meta Portal profiles may match it under any model/casing variant.
        val ripleyVariants = listOf(
            DeviceFacts("Portal TV", "ripley", ""),
            DeviceFacts("portaltv", "ripley", ""),
            DeviceFacts("portal", "ripley", ""),
            DeviceFacts("Portal", "RIPLEY", "", systemDevice = "ripley"),
            DeviceFacts("ripley_prod", "ripley", "1.44.4", systemDevice = "ripley"),
        )
        for (facts in ripleyVariants) {
            for (profile in portalProfiles) {
                assertFalse("${profile.id} must exclude Portal TV ($facts)", profile.matches(facts))
            }
            assertEquals("Portal TV ($facts) must fall back to generic", "generic", resolve(facts).profile.id)
        }
        // Touchscreen Portal codenames remain matched through the same resolution path.
        assertEquals("meta-portal-10-gen2", resolve(DeviceFacts("Portal", "omni", "")).profile.id)
        assertEquals("meta-portal-go", resolve(DeviceFacts("Portal", "terry", "")).profile.id)
        for (codename in listOf("aloha", "ohana", "cipher")) {
            assertEquals(
                "Portal codename $codename must resolve to meta-portal",
                "meta-portal",
                resolve(DeviceFacts("Portal", codename, "")).profile.id,
            )
        }
    }

    @Test fun crossRepoProfileCatalogParityFailsOnMissingExtraOrModifiedProfiles() {
        val paRepo = scratchDirectory("pa-profile-parity").toFile()
        try {
            val paProfiles = File(paRepo, PA_PROFILES_TREE_PATH).apply { mkdirs() }
            val bundledBytes = mapOf("a.yaml" to "a\n".toByteArray(), "b.yaml" to "b\n".toByteArray())
            bundledBytes.forEach { (name, bytes) -> File(paProfiles, name).writeBytes(bytes) }
            runGit(paRepo, "init", "-q")
            runGit(paRepo, "add", ".")
            runGit(paRepo, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-qm", "seed")
            // Dirty working tree is ignored; the Git ref is authoritative.
            File(paProfiles, "a.yaml").writeText("dirty checkout ignored\n")
            assertEquals(
                emptyList<String>(),
                compareProfileCatalogs(bundledBytes, readGitProfileTree(paRepo, "HEAD", PA_PROFILES_TREE_PATH)),
            )

            assertEquals(
                listOf("missing in Panel Assistant: b.yaml"),
                compareProfileCatalogs(bundledBytes, mapOf("a.yaml" to "a\n".toByteArray())),
            )
            assertEquals(
                listOf("missing in app: extra.yaml"),
                compareProfileCatalogs(bundledBytes, bundledBytes + ("extra.yaml" to "x\n".toByteArray())),
            )
            assertEquals(
                listOf("content differs: b.yaml"),
                compareProfileCatalogs(bundledBytes, bundledBytes + ("b.yaml" to "b\n\n".toByteArray())),
            )
        } finally {
            paRepo.deleteRecursively()
        }
    }

    @Test fun bundledProfilesMatchPairedPanelAssistantRefWhenConfigured() {
        val paRepoPath = System.getProperty("panelAssistant.paRepo")
            ?: System.getenv("PANEL_ASSISTANT_PA_REPO")
        assumeTrue("Set PANEL_ASSISTANT_PA_REPO to check live parity against Panel Assistant.", !paRepoPath.isNullOrBlank())
        val paRef = System.getProperty("panelAssistant.paRef")
            ?: System.getenv("PANEL_ASSISTANT_PA_REF")?.takeIf { it.isNotBlank() }
            ?: "main"
        val bundledBytes = BundledProfileFixtures.assetsDirectory.walkTopDown()
            .filter { it.isFile }
            .associate {
                it.relativeTo(BundledProfileFixtures.assetsDirectory).invariantSeparatorsPath to it.readBytes()
            }
        val paBytes = readGitProfileTree(File(paRepoPath!!), paRef, PA_PROFILES_TREE_PATH)
        val diffs = compareProfileCatalogs(bundledBytes, paBytes)
        assertEquals("Bundled profiles drifted from Panel Assistant at $paRef:\n${diffs.joinToString("\n")}", emptyList<String>(), diffs)
    }

    private fun compareProfileCatalogs(
        bundledByName: Map<String, ByteArray>,
        suppliedByName: Map<String, ByteArray>,
    ): List<String> {
        val problems = mutableListOf<String>()
        (bundledByName.keys - suppliedByName.keys).sorted().forEach {
            problems += "missing in Panel Assistant: $it"
        }
        (suppliedByName.keys - bundledByName.keys).sorted().forEach {
            problems += "missing in app: $it"
        }
        (bundledByName.keys intersect suppliedByName.keys).sorted().forEach { name ->
            if (!bundledByName.getValue(name).contentEquals(suppliedByName.getValue(name))) {
                problems += "content differs: $name"
            }
        }
        return problems
    }

    private fun readGitProfileTree(repo: File, ref: String, treePath: String): Map<String, ByteArray> {
        val revision = runGit(repo, "rev-parse", "--verify", "$ref^{commit}").toString(Charsets.UTF_8).trim()
        val names = runGit(repo, "ls-tree", "-r", "--name-only", "$revision:$treePath")
            .toString(Charsets.UTF_8)
            .lineSequence()
            .filter { it.isNotBlank() }
            .toList()
        return names.associateWith { name -> runGit(repo, "show", "$revision:$treePath/$name") }
    }

    private fun runGit(repo: File, vararg args: String): ByteArray {
        val builder = ProcessBuilder(listOf("git", "-C", repo.absolutePath) + args)
        builder.environment().keys.removeAll(setOf("GIT_DIR", "GIT_WORK_TREE", "GIT_INDEX_FILE"))
        val process = builder.start()
        val stdout = process.inputStream.readBytes()
        val stderr = process.errorStream.readBytes()
        val code = process.waitFor()
        check(code == 0) { "git ${args.joinToString(" ")} failed ($code): ${stderr.toString(Charsets.UTF_8)}" }
        return stdout
    }

    /**
     * Product-specific rows pin the externally observed fingerprints. The labelled collision rows are
     * especially important: they prove exact product/device and firmware branches outrank broad shared
     * SoC aliases without consulting a second compiled detector.
     */
    private fun resolutionMatrix(): List<ResolutionFixture> = listOf(
        ResolutionFixture("reference model", DeviceFacts("PX30_EVB", "px30", ""), "nspanel-pro"),
        ResolutionFixture("second-generation reference device", DeviceFacts("", "rk3326-s", ""), "nspanel-pro"),
        ResolutionFixture("firmware identity", DeviceFacts("unknown", "unknown", "NSPanel120P_3.7.1"), "nspanel-pro"),
        ResolutionFixture("exact model", DeviceFacts("TPA10", "unrelated", ""), "tpa10"),
        ResolutionFixture("exact device", DeviceFacts("unrelated", "tpa10", ""), "tpa10"),
        ResolutionFixture("exact rk3566 device", DeviceFacts("unrelated", "rk3566_t", ""), "zx-smt156"),
        ResolutionFixture("XL display codename", DeviceFacts("blake", "", ""), "shelly-wall-display-xl"),
        ResolutionFixture("modern display sku fallback", DeviceFacts("rk3326", "SAWD-5X00000000", ""), "shelly-wall-display-v2"),
        ResolutionFixture("X2i display sku", DeviceFacts("rk3326", "SAWD-5A1XX10EU0", ""), "shelly-wall-display-x2i"),
        ResolutionFixture("X2i as the bench unit reports itself", DeviceFacts("Jenna", "Jenna", "shelly_x2_1.0.0"), "shelly-wall-display-x2i"),
        ResolutionFixture("X1 display codename", DeviceFacts("stargate", "", ""), "shelly-wall-display-x1"),
        ResolutionFixture("X2 display codename", DeviceFacts("pegasus", "", ""), "shelly-wall-display-x2"),
        ResolutionFixture("X1i display codename", DeviceFacts("cally", "", ""), "shelly-wall-display-x1i"),
        ResolutionFixture("U1 display codename", DeviceFacts("maverick", "", ""), "shelly-wall-display-u1"),
        ResolutionFixture("D1 display codename", DeviceFacts("dayna", "", ""), "shelly-wall-display-d1"),
        ResolutionFixture("legacy display chipset", DeviceFacts("", "k400_mt6580", ""), "shelly-wall-display"),
        ResolutionFixture("sandboxed ioctl device", DeviceFacts("rk3576_u", "wf2489t", ""), "smt1019"),
        ResolutionFixture("ioctl device", DeviceFacts("rk3576_u", "wf1589t", ""), "wf1589t"),
        ResolutionFixture(
            "Sunworld P76S01 V0.02 build display",
            DeviceFacts("rk3576s_u", "rk3576s_u", "1.0.0", "P76S01-A14-55P-MIPI-720x1280-20260722-V0.02"),
            "sunworld-p76s01",
        ),
        ResolutionFixture(
            "generic RK3576S without P76S01 build display stays generic",
            DeviceFacts("rk3576s_u", "rk3576s_u", "1.0.0", "rk3576s_u-userdebug 14 UQ1A.240205.004.B1"),
            "generic",
        ),
        ResolutionFixture("vendor firmware", DeviceFacts("foo", "bar", "s9_android_1.1.0"), "s9e"),
        ResolutionFixture("s9e rk3566_r with S9_Android firmware", DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.0.2"), "s9e"),
        ResolutionFixture("s9e rk3566_r with S9_Android firmware and smatek navbar true", DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.1.0", smatekShowNavigationBar = "true"), "s9e"),
        ResolutionFixture("s9e rk3566_r with S9_Android firmware and smatek navbar false", DeviceFacts("rk3566_r", "rk3566_r", "S9_Android_1.0.2", smatekShowNavigationBar = "false"), "s9e"),
        ResolutionFixture("s9e PoE firmware", DeviceFacts("rk3566_r", "rk3566_r", "S9_AndroidPOE_1.0.1"), "s9e"),
        ResolutionFixture("generic rk3566_r without S9_Android firmware stays generic", DeviceFacts("rk3566_r", "rk3566_r", "", smatekShowNavigationBar = ""), "generic"),
        ResolutionFixture("generic rk3566_r with smatek navbar alone stays generic", DeviceFacts("rk3566_r", "rk3566_r", "", smatekShowNavigationBar = "true"), "generic"),
        ResolutionFixture("nspanel pro with smatek navbar stays nspanel", DeviceFacts("PX30_EVB", "px30_evb", "NSPanel120P_4.0.12", smatekShowNavigationBar = "true"), "nspanel-pro"),
        ResolutionFixture("non-s9e s900 product version stays generic", DeviceFacts("rk3566_r", "rk3566_r", "S900_1.0", smatekShowNavigationBar = ""), "generic"),
        ResolutionFixture("Smatek T6E/S6E on px30_evb with smatek-t6e variant", DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "smatek-t6e"), "smatek-t6e-s6e"),
        ResolutionFixture("Sznaner 86M/FX/F7 on px30_evb with sznaner variant", DeviceFacts("px30_evb", "px30_evb", "", px30EvbVariant = "sznaner"), "sznaner-px30"),
        ResolutionFixture("Naner Q10 Pro (Allwinner A133, board exdroid / product ceres_b3)", DeviceFacts("A133", "ceres-b3", "", board = "exdroid", product = "ceres_b3"), "sznaner-q10-pro"),
        ResolutionFixture("Allwinner A133 without exdroid/ceres_b3 board/product stays generic", DeviceFacts("A133", "ceres-b3", ""), "generic"),
        ResolutionFixture("collision: NSPanel Pro product_version outranks px30_evb_variant", DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12", px30EvbVariant = "smatek-t6e"), "nspanel-pro"),
        ResolutionFixture("collision: NSPanel Pro s6_android_ outranks sznaner variant", DeviceFacts("px30_evb", "px30_evb", "s6_android_2.9.9", px30EvbVariant = "sznaner"), "nspanel-pro"),
        ResolutionFixture("Portal 10 inch second generation", DeviceFacts("portal", "omni", ""), "meta-portal-10-gen2"),
        ResolutionFixture("Portal+ 15.6 inch first generation (aloha)", DeviceFacts("portal+", "aloha", "", hardware = "aloha"), "meta-portal-plus-gen1"),
        ResolutionFixture("Portal 10.1 inch first generation (ohana)", DeviceFacts("portal", "aloha", "", hardware = "ohana"), "meta-portal-10-gen1"),
        ResolutionFixture("Portal 1st gen without ro.hardware stays in family fallback", DeviceFacts("portal", "aloha", ""), "meta-portal"),
        ResolutionFixture("Portal+ 2nd gen", DeviceFacts("portal+", "cipher", ""), "meta-portal"),
        ResolutionFixture("Portal Mini", DeviceFacts("portal mini", "omni", ""), "meta-portal"),
        ResolutionFixture("Portal+ 1st gen without ro.hardware stays in family fallback", DeviceFacts("portal+", "aloha", ""), "meta-portal"),
        ResolutionFixture("Portal TV has no screen", DeviceFacts("portaltv", "ripley", ""), "generic"),
        ResolutionFixture("Portal codename under another model name stays in the family", DeviceFacts("unrelated", "omni", ""), "meta-portal"),
        ResolutionFixture("Portal model name on another device", DeviceFacts("portal", "unrelated", ""), "generic"),
        ResolutionFixture("Amazon Fire HD 10 (11th Gen, trona / KFTRWI)", DeviceFacts("KFTRWI", "trona", ""), "amazon-fire-hd-10-trona"),
        ResolutionFixture("Amazon Fire HD 10 Plus (KFTRPWI) does not match KFTRWI", DeviceFacts("KFTRPWI", "trona", ""), "generic"),
        ResolutionFixture("unknown fallback", DeviceFacts("mysterypanel", "unknowndev", ""), "generic"),
        ResolutionFixture("collision: exact codename over broad reference SoC", DeviceFacts("PX30_EVB", "Jenna", ""), "shelly-wall-display-x2i"),
        ResolutionFixture("collision: exact device over vendor firmware", DeviceFacts("tpa10", "tpa10", "s9_android_1.1.0"), "tpa10"),
        ResolutionFixture("collision: exact device over broad rk3576 model", DeviceFacts("rk3576_u", "wf2489t", "s9_android_1.1.0"), "smt1019"),
        ResolutionFixture(
            "collision: P76S01 build display over broad rk3576 model",
            DeviceFacts("rk3576_u", "rk3576s_u", "1.0.0", "P76S01-A14-55P-MIPI-720x1280-20260722-V0.02"),
            "sunworld-p76s01",
        ),
        ResolutionFixture("collision: exact rk3566 device over broad rk3576 model", DeviceFacts("rk3576_u", "rk3566_t", ""), "zx-smt156"),
        ResolutionFixture("collision: firmware identity over broad rk3576 model", DeviceFacts("rk3576_u", "unrelated", "NSPanel120P_3.7.1"), "nspanel-pro"),
        ResolutionFixture("case-insensitive identity", DeviceFacts("RK3576_U", "WF2489T", ""), "smt1019"),
    )

    private fun witness(group: ProfileMatchGroup): DeviceFacts {
        return branchWitnesses(group).first().facts
    }

    /**
     * Give every literal matcher value its own resolver input. A compound branch may use one fact per
     * field; repeated predicates for the same fact require an explicit fixture because an arbitrary pair
     * of equals/contains/starts-with predicates cannot be combined safely by a generic witness builder.
     */
    private fun branchWitnesses(group: ProfileMatchGroup): List<BranchWitness> {
        check(group.all.isNotEmpty()) { "match branch has no predicates" }
        val duplicateFields = group.all.groupBy { it.field }.filterValues { it.size > 1 }.keys
        check(duplicateFields.isEmpty()) {
            "generic witness builder cannot combine repeated fields $duplicateFields in $group"
        }
        return group.all.flatMapIndexed { predicateIndex, selectedPredicate ->
            selectedPredicate.values.map { selectedValue ->
                val values = mutableMapOf(
                    ProfileFact.MODEL to "unmatched-model",
                    ProfileFact.DEVICE to "unmatched-device",
                    ProfileFact.PRODUCT_VERSION to "unmatched-version",
                    ProfileFact.BUILD_DISPLAY to "unmatched-display",
                    ProfileFact.LINEAGE_DEVICE to "unmatched-lineage",
                    ProfileFact.SYSTEM_DEVICE to "unmatched-system-device",
                    ProfileFact.SMATEK_SHOW_NAVIGATIONBAR to "unmatched-smatek-navbar",
                    ProfileFact.OEM_PRODUCT_BRAND to "unmatched-oem-brand",
                    ProfileFact.PX30_EVB_VARIANT to "unmatched-px30-evb-variant",
                    ProfileFact.OEM_PRODUCT_NAME to "unmatched-oem-name",
                    ProfileFact.BUILD_TYPE to "unmatched-build-type",
                    ProfileFact.HARDWARE to "unmatched-hardware",
                    ProfileFact.BOARD to "unmatched-board",
                    ProfileFact.PRODUCT to "unmatched-product",
                )
                group.all.forEachIndexed { index, predicate ->
                    values[predicate.field] = if (index == predicateIndex) {
                        when (predicate.op) {
                            ProfileMatchOp.EQUALS -> selectedValue
                            ProfileMatchOp.NOT_EQUALS -> "$selectedValue-not-equal-witness"
                            ProfileMatchOp.STARTS_WITH -> "$selectedValue-witness-suffix"
                            ProfileMatchOp.CONTAINS -> "witness-prefix-$selectedValue-witness-suffix"
                        }
                    } else {
                        when (predicate.op) {
                            ProfileMatchOp.NOT_EQUALS -> "unmatched-${predicate.field.yamlName}"
                            else -> predicate.values.first()
                        }
                    }
                }
                BranchWitness(
                    predicateIndex = predicateIndex,
                    value = selectedValue,
                    facts = DeviceFacts(
                        model = values.getValue(ProfileFact.MODEL),
                        device = values.getValue(ProfileFact.DEVICE),
                        productVersion = values.getValue(ProfileFact.PRODUCT_VERSION),
                        buildDisplay = values.getValue(ProfileFact.BUILD_DISPLAY),
                        lineageDevice = values.getValue(ProfileFact.LINEAGE_DEVICE),
                        systemDevice = values.getValue(ProfileFact.SYSTEM_DEVICE),
                        smatekShowNavigationBar = values.getValue(ProfileFact.SMATEK_SHOW_NAVIGATIONBAR),
                        oemProductBrand = values.getValue(ProfileFact.OEM_PRODUCT_BRAND),
                        px30EvbVariant = values.getValue(ProfileFact.PX30_EVB_VARIANT),
                        oemProductName = values.getValue(ProfileFact.OEM_PRODUCT_NAME),
                        buildType = values.getValue(ProfileFact.BUILD_TYPE),
                        hardware = values.getValue(ProfileFact.HARDWARE),
                        board = values.getValue(ProfileFact.BOARD),
                        product = values.getValue(ProfileFact.PRODUCT),
                    ),
                )
            }
        }
    }

    private fun mismatchFacts(document: ProfileDocument): DeviceFacts = generateSequence(0) { it + 1 }
        .map { index -> DeviceFacts("unmatched-model-$index", "unmatched-device-$index", "unmatched-version-$index") }
        .first { !document.matches(it) }

    /** Negative probes are keyed by the declared operator, so they detect implementation broadening:
     * EQUALS must reject a superstring; STARTS_WITH must reject the same literal embedded mid-string. */
    private fun operatorNearMiss(
        predicate: ProfilePredicate,
        selectedValue: String,
        matchingFacts: DeviceFacts,
    ): DeviceFacts? {
        val nearValue = when (predicate.op) {
            ProfileMatchOp.EQUALS -> "$selectedValue-operator-near-miss"
            ProfileMatchOp.NOT_EQUALS -> selectedValue
            ProfileMatchOp.STARTS_WITH -> "operator-near-miss-$selectedValue"
            ProfileMatchOp.CONTAINS -> return null
        }
        return when (predicate.field) {
            ProfileFact.MODEL -> matchingFacts.copy(model = nearValue)
            ProfileFact.DEVICE -> matchingFacts.copy(device = nearValue)
            ProfileFact.PRODUCT_VERSION -> matchingFacts.copy(productVersion = nearValue)
            ProfileFact.BUILD_DISPLAY -> matchingFacts.copy(buildDisplay = nearValue)
            ProfileFact.LINEAGE_DEVICE -> matchingFacts.copy(lineageDevice = nearValue)
            ProfileFact.SYSTEM_DEVICE -> matchingFacts.copy(systemDevice = nearValue)
            ProfileFact.SMATEK_SHOW_NAVIGATIONBAR -> matchingFacts.copy(smatekShowNavigationBar = nearValue)
            ProfileFact.OEM_PRODUCT_BRAND -> matchingFacts.copy(oemProductBrand = nearValue)
            ProfileFact.PX30_EVB_VARIANT -> matchingFacts.copy(px30EvbVariant = nearValue)
            ProfileFact.OEM_PRODUCT_NAME -> matchingFacts.copy(oemProductName = nearValue)
            ProfileFact.BUILD_TYPE -> matchingFacts.copy(buildType = nearValue)
            ProfileFact.HARDWARE -> matchingFacts.copy(hardware = nearValue)
            ProfileFact.BOARD -> matchingFacts.copy(board = nearValue)
            ProfileFact.PRODUCT -> matchingFacts.copy(product = nearValue)
        }
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        val filesDir = scratchDirectory("bundled-profile-contract").toFile()
        return try {
            RuntimeProfileRegistry(
                filesDir = filesDir,
                preferences = MemoryPreferences(),
                bundledLoader = BundledProfileFixtures::rawByName,
                facts = facts,
                coreVersion = CORE_VERSION,
                clock = { 1_000L },
            ).resolveForStartup()
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun withRegistry(facts: DeviceFacts, block: (RuntimeProfileRegistry) -> Unit) {
        val filesDir = scratchDirectory("unofficial-profile-contract").toFile()
        try {
            block(
                RuntimeProfileRegistry(
                    filesDir = filesDir,
                    preferences = MemoryPreferences(),
                    bundledLoader = BundledProfileFixtures::rawByName,
                    facts = facts,
                    coreVersion = CORE_VERSION,
                    clock = { 1_000L },
                ),
            )
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private data class ResolutionFixture(
        val label: String,
        val facts: DeviceFacts,
        val expectedId: String,
    )

    private data class BranchWitness(
        val predicateIndex: Int,
        val value: String,
        val facts: DeviceFacts,
    )

    private data class BranchWitnessKey(
        val profileId: String,
        val groupIndex: Int,
        val predicateIndex: Int,
        val value: String,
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

    private companion object {
        const val PA_PROFILES_TREE_PATH = "custom_components/panel_assistant/device_profiles"
        val CORE_VERSION: String = BuildConfig.VERSION_NAME
        val OFF_CENTRE_LENS_IDS = setOf("meta-portal-10-gen2")
        val EXPECTED_BUNDLED_IDS = setOf(
            "amazon-fire-hd-10-trona",
            "generic",
            "meta-portal",
            "meta-portal-10-gen1",
            "meta-portal-10-gen2",
            "meta-portal-go",
            "meta-portal-plus-gen1",
            "nspanel-pro",
            "nspanel-pro-gen2",
            "s9e",
            "shelly-wall-display-d1",
            "shelly-wall-display-u1",
            "shelly-wall-display-v2",
            "shelly-wall-display-x1",
            "shelly-wall-display-x1i",
            "shelly-wall-display-x2",
            "shelly-wall-display-xl",
            "shelly-wall-display-x2i",
            "shelly-wall-display",
            "smatek-t6e-s6e",
            "smt1019",
            "sunworld-p76s01",
            "sznaner-px30",
            "sznaner-q10-pro",
            "tpa10",
            "wf1589t",
            "zx-smt156",
            "zx-smt97",
        )
        val EXPECTED_BUNDLED_SHA256 = mapOf(
            "amazon-fire-hd-10-trona.yaml" to "7fae391cdefadcb42dbc20b8765e8f2538e0c8691042bf03235a07712edfd7ce",
            "generic.yaml" to "16088624128aa375bc28fb747e535f93aa43c65881b5041a6fedc3ce4de056d2",
            "meta-portal.yaml" to "2ea15bb298b4533cafa1cf96c9a58c26112499d88d77bb1117348a3cc5d3e411",
            "meta-portal-10-gen1.yaml" to "9cbd812ab15ff777dfecf8ef63ae350f58445cf08a353f8b58575f76f9b721e2",
            "meta-portal-10-gen2.yaml" to "2f5ebd8765551e211f5e1e6aecd20003f585ee43413f87f0f2c58491d07de746",
            "meta-portal-plus-gen1.yaml" to "54dc80ffc6b92181c7c0487829b3a96c41d14fe519831f3e247f4878a62371e4",
            "meta-portal-go.yaml" to "414a13248292791f32e257ab442e6d5240c54ea4820f184154ecbc24e5a34e54",
            "nspanel-pro.yaml" to "229515a941c6c7531daa0a69b24c27cf206a41b510523e2237d0f830f6335843",
            "nspanel-pro-gen2.yaml" to "4c46439a226e8123b2eaa827208ae59db178683ba8863fbb4f0ba1d34332ce16",
            "s9e.yaml" to "09af9f45c98613b55925e87aa1b1cc67fe3567f8a960d29136ed85b443cbdcbe",
            "shelly-wall-display-d1.yaml" to "226c2c075b07f451fd44dc97c605c071227565fa44a1b150452c6e58048a5eeb",
            "shelly-wall-display-u1.yaml" to "2349728d86bacb814eff65244f8de4296ca334de92e16997e59eeac94a282228",
            "shelly-wall-display-v2.yaml" to "205f370588d08e5f5918a61f697d94eb534423d1a003077d67cf2e6b561e79c9",
            "shelly-wall-display-x1.yaml" to "d5e81ffe2c180bceca2eb354852a323e849ca9c5fe0f78c05357c12bd38b785b",
            "shelly-wall-display-x1i.yaml" to "7b48d01a568636f91a7108424f4a7d33e612b44830106fb32bcadb8b795893f7",
            "shelly-wall-display-x2.yaml" to "66445cfe143a0731b9fbbfa7b4585f40ea104e13ba713e82ccf9e79f87d55329",
            "shelly-wall-display-xl.yaml" to "60f09ce1c132f236ad60645485bb3b11de4911575b300df86b714cd03571e34c",
            "shelly-wall-display-x2i.yaml" to "c166c767d7183de94b4aea660b015d7b7cdf9366e846ff1785c5425a7e8f0cf1",
            "shelly-wall-display.yaml" to "8e9b5db87620de5756888198c7232d16b33f1fe345c57dff7d830e4f0680c4f7",
            "smatek-t6e-s6e.yaml" to "f48b59bc2e1fb1af86a4f4a73599763d6fef0dbdaaaf17e2a57ef7752bc5425d",
            "smt1019.yaml" to "496e23be4f9efb02797a2d8b1edac91903a0c352642245acfc668acd49011f62",
            "sunworld-p76s01.yaml" to "7eca6a4e1e280ea6c1d3860e0de2740d256dc25704ff6469f640032d22234ef1",
            "sznaner-px30.yaml" to "7fb8999d72dc613cc27ddb7c6caaf6899246780a4c0803492414feb1cf0f8939",
            "sznaner-q10-pro.yaml" to "7580cb4da067e40717810eb3f42ce58db25e770fe68ae54e4cc8f8c000199500",
            "tpa10.yaml" to "f0837229508e73e8fc98a14cb8f42ec7d15ed34b112eaf48b2da77143d386d18",
            "wf1589t.yaml" to "d899f9fce75bcd5dc55f10a546896a0164642ba3e4b93aec0300bbb217bfd0a2",
            "zx-smt156.yaml" to "69ff6e739efde26a708390e611370313af109b994eccb760e1daaa0a36e3f0f9",
            "zx-smt97.yaml" to "376d9fcde08908daf0d7d7f52c4f0cf279ca08247e2fa619d6b69c4d02482eee",
        )
        val EXPECTED_UNOFFICIAL_IDS = setOf(
            "community.amazon-echo-show-lineageos18",
            "community.amazon-echo-spot-lineageos18",
            "community.aqara-magicpad-s1",
            "community.aqara-magicpad-s1-pro",
            "community.cronos-lineageos18",
            "community.jbl-link-view",
            "community.lenovo-smart-clock-2",
            "community.lenovo-smart-display-7",
            "community.lenovo-smart-display-8-10",
            "community.lenovo-thinksmart-view-lineageos",
            "community.rpi4-konstakang-lineageos",
            "community.sunworld-yc-sm55p-p76s01",
            "community.yc-sm10p",
        )
        val EXPECTED_UNOFFICIAL_FILENAMES = setOf(
            "community-amazon-echo-show-lineageos18.yaml",
            "community-amazon-echo-spot-lineageos18.yaml",
            "community-aqara-magicpad-s1.yaml",
            "community-aqara-magicpad-s1-pro.yaml",
            "community-cronos-lineageos18.yaml",
            "community-jbl-link-view.yaml",
            "community-lenovo-smart-clock-2.yaml",
            "community-lenovo-smart-display-7.yaml",
            "community-lenovo-smart-display-8-10.yaml",
            "community-lenovo-thinksmart-view-lineageos.yaml",
            "community-rpi4-konstakang-lineageos.yaml",
            "community-sunworld-yc-sm55p-p76s01.yaml",
            "community-yc-sm10p.yaml",
        )
        val EXPECTED_UNOFFICIAL_SHA256 = mapOf(
            "community-amazon-echo-show-lineageos18.yaml" to
                "3df1cc963d5077e20f5fae73a3561ad02bf3230c3ed20a0e5131b2b3788816c3",
            "community-amazon-echo-spot-lineageos18.yaml" to
                "3276c9d779afcfbbe1b564e6c6d8d77a406e59c15257b9d872286d1312d4bc43",
            "community-aqara-magicpad-s1.yaml" to
                "142864973c91feb7013fb64c8ed10b7eee60299993460f05964f0635386768a3",
            "community-aqara-magicpad-s1-pro.yaml" to
                "19023fb5e139a82ae05e9d243cbd85ec67ff709fd5367a341ecc0dd603cd824a",
            "community-cronos-lineageos18.yaml" to
                "af8a8dd310f6e31c50bde05897a55b562234b0607d3e6776099026d9228aec36",
            "community-jbl-link-view.yaml" to
                "2a1251adbc41d1a13ae775f666a0a3376d2c7da067f9f877a6957bac4cc2a578",
            "community-lenovo-smart-clock-2.yaml" to
                "4ebde56b77012822e93ba4b9939a3272c885682f56aa4dc9cb2e67ee5f29d706",
            "community-lenovo-smart-display-7.yaml" to
                "517e4f3e031ac9715f49f61c44e03012692fb186b88d39d0fbc72134a1d7b138",
            "community-lenovo-smart-display-8-10.yaml" to
                "6e69dd7b60c52ad87dde37e4862d16f716dce125bdac3ae90736c4e4d43d0c96",
            "community-lenovo-thinksmart-view-lineageos.yaml" to
                "39feca7f1219fd69c38123ab7b08fbe6326127ec399888cc92d3d59d088e7a93",
            "community-rpi4-konstakang-lineageos.yaml" to
                "53d19935e662fde6402afa1fd135df31257782df4d5f19f22a4798a6f1951c77",
            "community-sunworld-yc-sm55p-p76s01.yaml" to
                "df4ff7605ec8c19156bdfb5d4db61732a8f082e3b671677842e41f01fa38678b",
            "community-yc-sm10p.yaml" to
                "aa53937550b5b670132b9a0eb8c698dca5dfc9d58e629d6a0d7001802bdb7d72",
        )

        /** Branch-level collisions belong here; matrix-level cross-profile collisions are pinned above. */
        val BRANCH_WITNESS_COLLISIONS: Map<BranchWitnessKey, String> = mapOf(
            BranchWitnessKey("shelly-wall-display", 0, 0, "stargate") to "shelly-wall-display-x1",
            BranchWitnessKey("shelly-wall-display", 0, 0, "pegasus") to "shelly-wall-display-x2",
            BranchWitnessKey("shelly-wall-display", 1, 0, "stargate") to "shelly-wall-display-x1",
            BranchWitnessKey("shelly-wall-display", 1, 0, "pegasus") to "shelly-wall-display-x2",
            BranchWitnessKey("shelly-wall-display-v2", 0, 0, "blake") to "shelly-wall-display-xl",
            BranchWitnessKey("shelly-wall-display-v2", 0, 0, "cally") to "shelly-wall-display-x1i",
            BranchWitnessKey("shelly-wall-display-v2", 0, 0, "maverick") to "shelly-wall-display-u1",
            BranchWitnessKey("shelly-wall-display-v2", 0, 0, "dayna") to "shelly-wall-display-d1",
            BranchWitnessKey("shelly-wall-display-v2", 1, 0, "blake") to "shelly-wall-display-xl",
            BranchWitnessKey("shelly-wall-display-v2", 1, 0, "cally") to "shelly-wall-display-x1i",
            BranchWitnessKey("shelly-wall-display-v2", 1, 0, "maverick") to "shelly-wall-display-u1",
            BranchWitnessKey("shelly-wall-display-v2", 1, 0, "dayna") to "shelly-wall-display-d1",
        )
    }
}
