package io.panelassistant.android.device.profile

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies the five device-profile parity fixes from firmware analysis:
 * - Shelly X2i 2.8.6+ HOME lockdown limitation update and Shelly 7-SKU matching / phantom SKU rejection.
 * - NSPanel Pro Gen 1 exclusion of PX30_Android11 (Gen 2) and 4.x Termux quiesce packages.
 * - Smatek S9E microphone, light_technology, 1920x1200 display geometry, and package entry.
 * - Tuya TPA10 SW_CAMERA_LENS_COVER (EV_SW code 9) and community Sunworld P76S01 notes.
 */
class DeviceProfileParityGapsTest {

    private val bundledById = BundledProfileFixtures.bundledById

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

    private fun withRegistry(facts: DeviceFacts, block: (RuntimeProfileRegistry) -> Unit) {
        val filesDir = scratchDirectory("device-profile-parity-gaps").toFile()
        try {
            block(
                RuntimeProfileRegistry(
                    filesDir = filesDir,
                    preferences = MemoryPreferences(),
                    bundledLoader = BundledProfileFixtures::rawByName,
                    facts = facts,
                    coreVersion = BuildConfig.VERSION_NAME,
                    clock = { 1_000L },
                ),
            )
        } finally {
            filesDir.deleteRecursively()
        }
    }

    private fun resolve(facts: DeviceFacts): ResolvedProfile {
        lateinit var resolved: ResolvedProfile
        withRegistry(facts) { resolved = it.resolveForStartup() }
        return resolved
    }

    @Test fun nspanelProExcludesPx30Android11AndDeclaresTermuxQuiescePackages() {
        val gen1 = bundledById.getValue("nspanel-pro").document
        val gen2FactsMatrix = listOf(
            DeviceFacts("unknown", "PX30_Android11", ""),
            DeviceFacts("PX30_Android11", "unknown", ""),
            DeviceFacts("PX30_Android11", "PX30_Android11", ""),
            DeviceFacts("PX30_Android11", "PX30_Android11", "NSPanel86P_4.9.0"),
            DeviceFacts("rk3326", "px30_android11", "unknown"),
            DeviceFacts("px30_evb", "PX30_Android11", "NSPanel86P_4.9.0"),
        )
        for (facts in gen2FactsMatrix) {
            assertFalse("Gen 1 matcher must not collide with Gen 2 facts: $facts", gen1.matches(facts))
        }
        for (facts in listOf(
            DeviceFacts("PX30_Android11", "PX30_Android11", "NSPanel86P_4.9.0"),
            DeviceFacts("rk3326", "px30_android11", "unknown"),
            DeviceFacts("px30_evb", "PX30_Android11", "NSPanel86P_4.9.0"),
            DeviceFacts("unknown", "PX30_Android11", ""),
        )) {
            withRegistry(facts) { registry ->
                assertEquals("$facts", "nspanel-pro-gen2", registry.resolveForStartup().profile.id)
                val summaries = registry.list().associateBy { it.ref.id }
                assertTrue("Gen 2 must be eligible for $facts", summaries.getValue("nspanel-pro-gen2").matchesThisDevice)
                assertFalse("Gen 1 must NOT be eligible in catalogue for $facts", summaries.getValue("nspanel-pro").matchesThisDevice)
            }
        }
        assertTrue("Gen 1 matcher still matches px30_evb", gen1.matches(DeviceFacts("px30_evb", "px30_evb", "NSPanel86P_4.0.12")))
        assertTrue("Gen 1 matcher still matches exact px30", gen1.matches(DeviceFacts("PX30_EVB", "px30", "")))

        val packageIds = gen1.provisioning.packages.map { it.packageName }.toSet()
        assertTrue("com.eWeLinkControlPanel" in packageIds)
        assertTrue("com.termux" in packageIds)
        assertTrue("com.termux.boot" in packageIds)
        assertEquals(emptyList<ProfileIssue>(), ProfileValidator.validate(gen1, BuildConfig.VERSION_NAME, bundled = true))

        // A match group with only not_equals predicates would match arbitrary panels and must be rejected.
        val negatedOnly = gen1.copy(
            match = gen1.match.copy(
                any = listOf(
                    ProfileMatchGroup(
                        priority = 900,
                        all = listOf(ProfilePredicate(ProfileFact.DEVICE, ProfileMatchOp.NOT_EQUALS, listOf("px30_android11"))),
                    ),
                ),
            ),
        )
        assertTrue(
            "match group with only not_equals must be rejected",
            ProfileValidator.validate(negatedOnly, BuildConfig.VERSION_NAME, bundled = false)
                .any { it.path == "match.any[0].all" && it.severity == ProfileIssueSeverity.ERROR },
        )
    }

    @Test fun shellySevenSkusMatchAndPhantomAtlantisSawd1AreRejected() {
        val legacy = bundledById.getValue("shelly-wall-display").document
        assertFalse("phantom atlantis must not match legacy shelly", legacy.matches(DeviceFacts("atlantis", "atlantis", "")))
        assertFalse("phantom sawd-1 must not match legacy shelly", legacy.matches(DeviceFacts("SAWD-1A1XX10EU1", "SAWD-1A1XX10EU1", "")))
        assertEquals("generic", resolve(DeviceFacts("atlantis", "atlantis", "")).profile.id)
        assertEquals("generic", resolve(DeviceFacts("SAWD-1A1XX10EU1", "SAWD-1A1XX10EU1", "")).profile.id)

        val sevenSkus = listOf(
            DeviceFacts("stargate", "stargate", "") to "shelly-wall-display-x1",
            DeviceFacts("SAWD-0A1XX10EU1", "SAWD-0A1XX10EU1", "") to "shelly-wall-display-x1",
            DeviceFacts("pegasus", "pegasus", "") to "shelly-wall-display-x2",
            DeviceFacts("SAWD-2A1XX10EU1", "SAWD-2A1XX10EU1", "") to "shelly-wall-display-x2",
            DeviceFacts("blake", "blake", "") to "shelly-wall-display-xl",
            DeviceFacts("SAWD-3A1XE10EU2", "SAWD-3A1XE10EU2", "") to "shelly-wall-display-xl",
            DeviceFacts("jenna", "jenna", "") to "shelly-wall-display-x2i",
            DeviceFacts("SAWD-5A1XX10EU0", "SAWD-5A1XX10EU0", "") to "shelly-wall-display-x2i",
            DeviceFacts("cally", "cally", "") to "shelly-wall-display-x1i",
            DeviceFacts("SAWD-6A1XX10EU0", "SAWD-6A1XX10EU0", "") to "shelly-wall-display-x1i",
            DeviceFacts("maverick", "maverick", "") to "shelly-wall-display-u1",
            DeviceFacts("SAWD-4A1XE10US0", "SAWD-4A1XE10US0", "") to "shelly-wall-display-u1",
            DeviceFacts("dayna", "dayna", "") to "shelly-wall-display-d1",
            DeviceFacts("SAWD-6A0XX0EU0", "SAWD-6A0XX0EU0", "") to "shelly-wall-display-d1",
        )
        for ((facts, expectedId) in sevenSkus) {
            assertEquals("$facts", expectedId, resolve(facts).profile.id)
        }

        val x2i = bundledById.getValue("shelly-wall-display-x2i").document
        assertTrue(
            "outdated 2.8.0 Uninstall all updates note must be removed",
            x2i.metadata.limitations.none { "since firmware 2.8.0" in it },
        )
        assertTrue(
            "2.8.6+ HOME lockdown note should distinguish WallDisplayV2 from Gen 1 DeviceAdminBridge stub",
            x2i.metadata.limitations.any {
                "2.8.6" in it && "HOME" in it && "WallDisplayV2" in it && "DeviceAdminBridge" in it
            },
        )
    }

    @Test fun metaPortalProfilesDeclareAiserviceTamingWithKeepListNotes() {
        val keepListPackages = setOf(
            "com.android.camera2",
            "com.facebook.alohasdk.virtualcameramanager",
            "com.facebook.alohaapps.settings",
            "com.facebook.aloha.deviceidentity",
            "com.facebook.alohaservices.alohausers",
        )
        for (id in listOf("meta-portal-10-gen2", "meta-portal-go", "meta-portal")) {
            val doc = bundledById.getValue(id).document
            val byPkg = doc.provisioning.packages.associateBy { it.packageName }

            val aiservice = requireNotNull(byPkg["com.facebook.portal.aiservice"]) {
                "$id must declare com.facebook.portal.aiservice"
            }
            assertEquals("$id aiservice desired_state", ProfilePackageDesiredState.DISABLED, aiservice.desiredState)
            assertEquals("$id aiservice importance", ProfileProvisioningImportance.RECOMMENDED, aiservice.importance)
            for (kept in keepListPackages) {
                assertFalse("$id must not disable keep-list package $kept", kept in byPkg)
                assertTrue("$id aiservice note must document keep-list package $kept", kept in aiservice.note)
            }

            val presence = requireNotNull(byPkg["com.facebook.alohaservices.presence"]) {
                "$id must declare optional com.facebook.alohaservices.presence"
            }
            assertEquals("$id presence desired_state", ProfilePackageDesiredState.DISABLED, presence.desiredState)
            assertEquals("$id presence importance", ProfileProvisioningImportance.OPTIONAL, presence.importance)
            assertTrue(
                "$id presence note must preserve settings/account/ADB keep-list packages",
                "com.facebook.alohaapps.settings" in presence.note &&
                    "com.facebook.aloha.deviceidentity" in presence.note &&
                    "com.facebook.alohaservices.alohausers" in presence.note,
            )

            assertEquals(
                "$id must validate cleanly with no issues",
                emptyList<ProfileIssue>(),
                ProfileValidator.validate(doc, BuildConfig.VERSION_NAME, bundled = true),
            )
        }
    }

    @Test fun s9eTpa10AndCommunitySunworldParityFieldsValidateCleanly() {
        val s9e = bundledById.getValue("s9e")
        assertEquals(true, s9e.document.hardware.microphoneDeclared)
        assertEquals("Ambient light", s9e.document.sensors.lightTechnology)
        val s9eGeometry = requireNotNull(s9e.profile().displayGeometry(1920, 1200))
        assertEquals(240, s9eGeometry.factoryBaseDpi)
        assertEquals(10.0, requireNotNull(s9eGeometry.physical).diagonalInches, 1e-6)
        assertTrue("com.DeviceTest" in s9e.document.provisioning.packages.map { it.packageName })
        assertEquals(emptyList<ProfileIssue>(), ProfileValidator.validate(s9e.document, BuildConfig.VERSION_NAME, bundled = true))

        val tpa10 = bundledById.getValue("tpa10").document
        assertTrue(
            "tpa10 must declare SW_CAMERA_LENS_COVER (EV_SW code 9)",
            tpa10.input.evdevButtons.any { it.code == 9 && it.sw && it.eventType == "KEYCODE_CAMERA_COVER" },
        )
        assertEquals(emptyList<ProfileIssue>(), ProfileValidator.validate(tpa10, BuildConfig.VERSION_NAME, bundled = true))

        val sunworld = BundledProfileFixtures.unofficial.single { it.document.id == "community.sunworld-yc-sm55p-p76s01" }.document
        val sunworldWebView = requireNotNull(sunworld.provisioning.software.webView)
        assertEquals(listOf("arm64-v8a"), sunworldWebView.abis)
        assertEquals(listOf("com.google.android.webview"), sunworldWebView.providers)
        assertTrue(sunworld.metadata.limitations.any { "arm64-v8a" in it && "com.google.android.webview" in it })
        assertTrue(sunworld.metadata.limitations.any { "com.portworld.humansensor" in it })
        assertEquals(emptyList<ProfileIssue>(), ProfileValidator.validate(sunworld, BuildConfig.VERSION_NAME, bundled = false))
    }
}
