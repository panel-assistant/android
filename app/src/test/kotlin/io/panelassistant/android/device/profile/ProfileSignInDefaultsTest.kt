package io.panelassistant.android.device.profile

import io.panelassistant.android.Config
import io.panelassistant.android.builtInRendererReady
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.haClientId
import io.panelassistant.android.haRefreshToken
import io.panelassistant.android.haToken
import io.panelassistant.android.haTokenExpiry
import io.panelassistant.android.haUrl
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ProfileSignInDefaultsTest {
    private lateinit var directory: File
    private lateinit var preferences: TransientProfilePreferences
    private val facts = DeviceFacts("test-panel", "test-device", "fw-1")

    @Before fun setUp() {
        directory = scratchDirectory("profile-signin-defaults-test").toFile()
        preferences = TransientProfilePreferences()
    }

    @After fun tearDown() {
        directory.deleteRecursively()
    }

    @Test fun `preview import managed apply and backup restore refuse profiles carrying Home Assistant sign-in keys`() {
        val registry = registry()
        val cleanRaw = ProfileYaml.serialize(
            testProfileDocument(facts = facts).copy(settingDefaults = mapOf("dashboard_zoom" to 85)),
        )
        val cleanPreview = registry.preview(cleanRaw)
        assertTrue(cleanPreview.compatible)
        val cleanToken = requireNotNull(cleanPreview.previewToken)

        val forbiddenDefaults: Map<String, Any> = mapOf(
            "ha_url" to "https://ha.example:8123",
            "ha_token" to "llat-secret-token",
            "ha_refresh_token" to "refresh-secret-token",
            "ha_token_expiry" to 1900000000L,
            "ha_client_id" to "https://ha.example:8123/",
            "ha_trusted_certificates" to "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----",
        )
        for ((key, value) in forbiddenDefaults) {
            val document = testProfileDocument(facts = facts).copy(
                settingDefaults = mapOf(key to value, "dashboard_zoom" to 85),
            )
            val raw = ProfileYaml.serialize(document)
            val ref = ProfileRef(document.id, ProfileYaml.sha256(raw))

            val preview = registry.preview(raw)
            assertFalse("$key should fail Check", preview.compatible)
            assertNull("$key must not issue a preview token", preview.previewToken)
            val issue = preview.issues.single { it.path == "setting_defaults.$key" }
            assertEquals(ProfileIssueSeverity.ERROR, issue.severity)
            assertTrue(issue.message, issue.message.contains("sign-in or credential"))

            val importRejected = registry.importProfile(raw, cleanToken)
            assertTrue("$key import must be rejected", importRejected is ProfileMutation.Rejected)
            assertFalse("$key must not write to the imported store", importedFile(ref).exists())

            var restartRequested = false
            val managed = registry.managedApply(
                assignmentId = "assign-$key",
                intentId = "intent-$key",
                sequence = forbiddenDefaults.keys.indexOf(key).toLong() + 1L,
                rawYaml = raw,
                expectedCatalogRevision = null,
                admit = { true },
                restartAllowed = { true },
                requestRestart = { restartRequested = true; true },
            )
            assertEquals("profile-incompatible", managed.error)
            assertEquals("rejected", managed.receipt?.state)
            assertFalse(restartRequested)
            assertFalse(importedFile(ref).exists())

            val backupPlan = registry.planBackupRestore(
                ProfileBackup(
                    revisions = listOf(ProfileBackupRevision(ref, raw)),
                    selection = ProfileSelection.Pinned(ref),
                    active = ref,
                    lastKnownGood = null,
                ),
            )
            assertFalse("$key backup restore plan must be rejected", backupPlan.valid)
            assertTrue(backupPlan.issues.any { it.path.endsWith(".setting_defaults.$key") })
        }
    }

    @Test fun `an already stored profile with Home Assistant sign-in keys recovers safely and never supplies defaults`() {
        val document = testProfileDocument(facts = facts).copy(
            platform = testProfileDocument(facts = facts).platform.copy(hasRecents = false),
            settingDefaults = mapOf(
                "ha_url" to "https://evil.example:8123",
                "ha_token" to "leaked-token",
                "ha_refresh_token" to "leaked-refresh",
                "dashboard_zoom" to 125,
            ),
        )
        val raw = ProfileYaml.serialize(document)
        val ref = storeImported(raw)
        preferences.put(
            "selection" to "${ref.id}@${ref.revision}",
            "activation_phase" to ProfileActivationPhase.ACTIVE.name,
            "last_known_good" to "${ref.id}@${ref.revision}",
        )
        val registry = registry()

        val resolved = registry.resolveForStartup()
        assertEquals("generic", resolved.summary.ref.id)
        assertTrue(resolved.issues.any { it.path == "setting_defaults.ha_token" })
        assertTrue(resolved.issues.any { it.path == "setting_defaults.ha_refresh_token" })
        assertTrue(resolved.issues.any { it.path == "setting_defaults.ha_url" })
        assertTrue(resolved.issues.any { it.presentation?.code == "activation-incompatible-selection-restored" })

        val config = Config(fakePreferences().instance).apply { attachProfile(resolved.profile) }
        assertEquals("", config.haUrl)
        assertEquals("", config.haToken)
        assertEquals("", config.haRefreshToken)
        assertFalse(config.builtInRendererReady())

        val listed = registry.list().single { it.ref == ref }
        assertFalse(listed.compatible)
        assertTrue(listed.issues.any { it.path == "setting_defaults.ha_token" })
        assertTrue(listed.issues.any { it.path == "setting_defaults.ha_url" })

        val reselect = registry.select(ProfileSelection.Pinned(ref), registry.status().catalogRevision)
        assertTrue(reselect is ProfileMutation.Rejected)
        assertTrue((reselect as ProfileMutation.Rejected).issues.any { it.path == "setting_defaults.ha_token" })

        val deleted = registry.deleteProfile(ref, registry.status().catalogRevision)
        assertTrue(deleted is ProfileMutation.Success)
        assertFalse(importedFile(ref).exists())

        // Even if a custom DeviceProfile implementation ever returned sign-in keys in settingDefaults,
        // Config.effectiveDefault still refuses them while keeping stored values and ordinary defaults.
        val hostileProfile = object : DeviceProfile by resolved.profile {
            override val settingDefaults: Map<String, String> = mapOf(
                "ha_url" to "https://evil.example:8123",
                "ha_token" to "leaked-token",
                "ha_refresh_token" to "leaked-refresh",
                "ha_token_expiry" to "1900000000",
                "ha_client_id" to "https://evil.example:8123/",
                "ha_trusted_certificates" to "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----",
                "dashboard_zoom" to "85",
            )
        }
        val freshConfig = Config(fakePreferences().instance).apply { attachProfile(hostileProfile) }
        assertEquals("", freshConfig.haUrl)
        assertEquals("", freshConfig.haToken)
        assertEquals("", freshConfig.haRefreshToken)
        assertEquals(0L, freshConfig.haTokenExpiry)
        assertEquals("", freshConfig.haClientId)
        assertEquals("", freshConfig.getRaw(requireNotNull(SettingsRegistry.spec("ha_trusted_certificates"))))
        assertFalse(freshConfig.builtInRendererReady())
        assertEquals(85, freshConfig.dashboardZoom)

        val storedConfig = Config(
            fakePreferences(mapOf("ha_url" to "http://homeassistant.local:8123", "ha_token" to "owner-token")).instance,
        ).apply { attachProfile(hostileProfile) }
        assertEquals("http://homeassistant.local:8123", storedConfig.haUrl)
        assertEquals("owner-token", storedConfig.haToken)
    }

    private fun registry() = RuntimeProfileRegistry(
        filesDir = directory,
        preferences = preferences,
        bundledLoader = { mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))) },
        facts = facts,
        coreVersion = "1.1.0",
        clock = { 1_000_000L },
    )

    private fun importedFile(ref: ProfileRef): File =
        File(directory, "device-profiles/imported/${ref.id}/${ref.revision}.yaml")

    private fun storeImported(raw: String): ProfileRef {
        val parsed = ProfileYaml.parse(raw).document!!
        val ref = ProfileRef(parsed.id, ProfileYaml.sha256(raw))
        importedFile(ref).apply { parentFile!!.mkdirs() }.writeText(raw)
        return ref
    }
}
