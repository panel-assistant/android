package io.panelassistant.android.platform

import android.content.ContextWrapper
import android.content.Intent
import io.panelassistant.android.Config
import io.panelassistant.android.dashboard.SettingsBeforeVersion1
import io.panelassistant.android.control.FakeScreenPower
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.device.profile.DeviceFacts
import io.panelassistant.android.device.profile.EvdevDeviceInspector
import io.panelassistant.android.device.profile.ProfileMutation
import io.panelassistant.android.device.profile.ProfilePreferences
import io.panelassistant.android.device.profile.ProfileSelection
import io.panelassistant.android.device.profile.RuntimeProfileRegistry
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.setupEverCompleted
import io.panelassistant.android.testsupport.scratchDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PanelDeviceAdminReceiverTest {
    @Test fun anInstallerClaimCannotBlockUninstallDuringAnUnfinishedFirstRun() {
        val prefs = fakePreferences(mapOf(
            "device_local_setup_identity_confirmed" to true,
            "ha_url" to "http://ha.local:8123",
        ))
        val config = Config(prefs.instance)
        val power = FakeScreenPower().apply { adminActive = true }

        PanelDeviceAdminReceiver({ config }, { power }).onEnabled(ContextWrapper(null), Intent())

        assertFalse(config.setupEverCompleted)
        assertFalse(power.isDeviceAdminActive())
        assertFalse(power.lockNow())
    }

    @Test fun anAdminClaimedWhileSettingsFromBeforeVersion1AreRefusedCannotBlockUninstall() {
        val power = FakeScreenPower().apply { adminActive = true }

        PanelDeviceAdminReceiver({ throw SettingsBeforeVersion1.Refused() }, { power }).onEnabled(ContextWrapper(null), Intent())

        assertFalse(power.isDeviceAdminActive())
    }

    @Test fun startupReleasesAnAdminLeftByAnAbandonedInstallation() {
        val config = Config(fakePreferences().instance)
        val power = FakeScreenPower().apply { adminActive = true }

        reconcileSetupDeviceAdmin(config, power)

        assertFalse(config.setupEverCompleted)
        assertFalse(power.isDeviceAdminActive())
    }

    @Test fun aCompletedPanelKeepsItsRootlessScreenLockWhileItsConnectionNeedsRepair() {
        val config = Config(fakePreferences().instance).apply { setupEverCompleted = true }
        val power = FakeScreenPower().apply { adminActive = true }

        PanelDeviceAdminReceiver({ config }, { power }).onEnabled(ContextWrapper(null), Intent())
        reconcileSetupDeviceAdmin(config, power)

        assertTrue(power.isDeviceAdminActive())
        assertTrue(power.lockNow())
    }

    @Test fun aConfiguredLegacyPanelMigratesBeforeItsAdminEligibilityIsDecided() {
        val config = Config(fakePreferences(mapOf("ha_url" to "http://ha.local:8123")).instance)
        val power = FakeScreenPower().apply { adminActive = true }

        PanelDeviceAdminReceiver({ config }, { power }).onEnabled(ContextWrapper(null), Intent())
        reconcileSetupDeviceAdmin(config, power)

        assertTrue(config.setupEverCompleted)
        assertTrue(power.isDeviceAdminActive())
        assertTrue(power.lockNow())
    }

    @Test fun startupReleasesAnUnneededAdminOnACompletedPanel() {
        val config = Config(fakePreferences().instance).apply { setupEverCompleted = true }
        val power = FakeScreenPower().apply { adminActive = true }

        reconcileSetupDeviceAdmin(config, power, adminRequired = false)

        assertTrue(config.setupEverCompleted)
        assertFalse(power.isDeviceAdminActive())
        assertFalse(power.lockNow())
    }

    @Test fun startupDoesNothingWhenAdminIsUnneededAndAlreadyInactive() {
        val config = Config(fakePreferences().instance).apply { setupEverCompleted = true }
        val power = FakeScreenPower().apply { adminActive = false }

        reconcileSetupDeviceAdmin(config, power, adminRequired = false)

        assertTrue(config.setupEverCompleted)
        assertFalse(power.isDeviceAdminActive())
    }

    @Test fun receiverKeepsAdminOnCompletedPanelSoOlderPanelAssistantCanUpgradeFirst() {
        val config = Config(fakePreferences().instance).apply { setupEverCompleted = true }
        val power = FakeScreenPower().apply { adminActive = true }

        PanelDeviceAdminReceiver({ config }, { power }).onEnabled(ContextWrapper(null), Intent())

        assertTrue(power.isDeviceAdminActive())
        reconcileSetupDeviceAdmin(config, power, adminRequired = false)
        assertFalse(power.isDeviceAdminActive())
    }

    @Test fun pendingBrightnessZeroActivationRollbackPreservesDeviceAdminUntilCommit() {
        val directory = scratchDirectory("device-admin-profile-rollback").toFile()
        val stored = linkedMapOf<String, Any>()
        var rejectNextPut = false
        val preferences = object : ProfilePreferences {
            override fun getString(key: String, default: String) = stored[key] as? String ?: default
            override fun getLong(key: String, default: Long) = stored[key] as? Long ?: default
            override fun put(vararg values: Pair<String, Any?>): Boolean {
                if (rejectNextPut) {
                    rejectNextPut = false
                    return false
                }
                values.forEach { (key, value) -> if (value == null) stored.remove(key) else stored[key] = value }
                return true
            }
        }
        val facts = DeviceFacts(model = "Portal", device = "cipher", productVersion = "fw-1")
        val portalYaml = BundledProfileFixtures.bundledById.getValue("meta-portal").rawYaml
        val bundled = mapOf(
            "meta-portal.yaml" to portalYaml,
            "generic.yaml" to BundledProfileFixtures.bundledById.getValue("generic").rawYaml,
        )
        fun registry() = RuntimeProfileRegistry(
            filesDir = directory,
            preferences = preferences,
            bundledLoader = { bundled },
            facts = facts,
            coreVersion = "1.1.0",
            clock = { 1_000L },
            evdevInspector = EvdevDeviceInspector { null },
        )
        try {
            val config = Config(fakePreferences().instance).apply { setupEverCompleted = true }
            val power = FakeScreenPower().apply { adminActive = true }

            // Initial healthy boot on the real bundled Meta Portal profile keeps device admin.
            val initialRegistry = registry()
            val initial = initialRegistry.resolveForStartup()
            assertEquals("meta-portal", initial.profile.id)
            assertNull(initial.activationGeneration)
            commitProfileStartupAndReconcileAdmin(
                initialRegistry, initial.activationGeneration, config, initial.profile, power,
            )
            assertTrue(power.isDeviceAdminActive())

            // Stage a custom brightness-zero profile over the active Meta Portal profile.
            val dimYaml = portalYaml
                .replace("id: meta-portal", "id: custom-portal-dim")
                .replace("screen.screen-timeout", "screen.brightness-zero")
                .replace("screen_off: screen-timeout", "screen_off: brightness-zero")
            val preview = initialRegistry.preview(dimYaml)
            assertTrue(preview.issues.toString(), preview.compatible)
            assertTrue(initialRegistry.importProfile(dimYaml, preview.previewToken!!) is ProfileMutation.Success)
            val dimRef = preview.summary!!.ref
            assertTrue(
                initialRegistry.select(ProfileSelection.Pinned(dimRef), initialRegistry.status().catalogRevision)
                    is ProfileMutation.Success,
            )

            // Startup resolves the pending brightness-zero activation: early unfinished-install cleanup
            // must NOT release the admin before activation commits.
            val failedBootRegistry = registry()
            val applying = failedBootRegistry.resolveForStartup()
            assertEquals("custom-portal-dim", applying.profile.id)
            assertEquals(ScreenOff.BRIGHTNESS_ZERO, applying.profile.screenOff)
            assertNotNull(applying.activationGeneration)
            reconcileSetupDeviceAdmin(config, power)
            assertTrue("early startup must keep device admin before activation commits", power.isDeviceAdminActive())

            // If persisting healthy activation fails, admin must stay active too.
            rejectNextPut = true
            var persistFailed = false
            try {
                commitProfileStartupAndReconcileAdmin(
                    failedBootRegistry, applying.activationGeneration, config, applying.profile, power,
                )
            } catch (_: IllegalStateException) {
                persistFailed = true
            }
            assertTrue(persistFailed)
            assertTrue("failed activation commit must keep device admin for rollback", power.isDeviceAdminActive())

            // Rollback restart restores the Meta Portal profile with its device admin intact.
            val rollbackRegistry = registry()
            val rolledBack = rollbackRegistry.resolveForStartup()
            assertEquals("meta-portal", rolledBack.profile.id)
            assertEquals(ScreenOff.SCREEN_TIMEOUT, rolledBack.profile.screenOff)
            commitProfileStartupAndReconcileAdmin(
                rollbackRegistry, rolledBack.activationGeneration, config, rolledBack.profile, power,
            )
            assertTrue(power.isDeviceAdminActive())
            assertTrue(power.lockNow())

            // Once a subsequent brightness-zero activation actually commits healthy, admin is released.
            assertTrue(
                rollbackRegistry.select(ProfileSelection.Pinned(dimRef), rollbackRegistry.status().catalogRevision)
                    is ProfileMutation.Success,
            )
            val healthyRegistry = registry()
            val committing = healthyRegistry.resolveForStartup()
            assertEquals("custom-portal-dim", committing.profile.id)
            assertNotNull(committing.activationGeneration)
            var markedHealthy: Long? = null
            commitProfileStartupAndReconcileAdmin(
                healthyRegistry, committing.activationGeneration, config, committing.profile, power,
                onActivationMarkedHealthy = { markedHealthy = it },
            )
            assertEquals(committing.activationGeneration, markedHealthy)
            assertFalse("committed brightness-zero activation must release unneeded device admin", power.isDeviceAdminActive())
        } finally {
            directory.deleteRecursively()
        }
    }
}
