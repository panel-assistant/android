package io.panelassistant.android.device.profile

import io.panelassistant.android.dashboard.EntityCatalogStorePreOpen
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Invariant: a configuration vault that verifies carries every imported profile revision the panel holds,
 * so a recovery from that vault alone resolves the pinned custom revision again. Excludes revisions over
 * the vault's size limit, which it never carried.
 *
 * Production pieces in isolated files: the registry's own import writes the revision, the vault capture and
 * read-back the backup uses, the restore's profile step, then a fresh registry over the recovered files.
 * The pin itself is configuration, which the vault's rows carry; here its preferences survive as they would.
 */
class ProfileVaultRecoveryTest {
    private lateinit var directory: File
    private val preferences = Preferences()
    private val facts = DeviceFacts("test-panel", "test-device", "fw-1")
    private val generic = ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))
    private val row = ConfigVault.StateRow("config", "ha_url", "string", "https://ha.example.test", 1L)

    private class Preferences : ProfilePreferences {
        private val values = linkedMapOf<String, Any>()
        override fun getString(key: String, default: String) = values[key] as? String ?: default
        override fun getLong(key: String, default: Long) = values[key] as? Long ?: default
        override fun put(vararg values: Pair<String, Any?>): Boolean {
            values.forEach { (key, value) -> if (value == null) this.values.remove(key) else this.values[key] = value }
            return true
        }
    }

    @Before fun setUp() { directory = scratchDirectory("profile-vault-recovery").toFile() }
    @After fun tearDown() { directory.deleteRecursively() }

    private fun registry() = RuntimeProfileRegistry(
        filesDir = directory,
        preferences = preferences,
        bundledLoader = { mapOf("generic.yaml" to generic) },
        facts = facts,
        coreVersion = "1.0.0",
        clock = { 1000L },
    )

    private val imported get() = File(directory, "device-profiles/imported")
    private val vaultDir get() = File(directory, ConfigVault.VAULT_DIRECTORY)

    /** The capture and its read-back, as writeVerifiedConfigurationBackup proves them. */
    private fun verifiedCapture(): Map<String, String> {
        val profiles = EntityCatalogStorePreOpen.vaultedProfiles(directory)
        val written = requireNotNull(ConfigVault.write(vaultDir, ConfigVault.Export(listOf(row), profiles), 2000L))
        val readBack = requireNotNull(ConfigVault.decode(written.readText()))
        assertEquals("the read-back matches what was captured", profiles, readBack.profiles)
        return profiles
    }

    @Test fun aRecoveryFromTheVaultAloneKeepsThePinnedCustomRevision() {
        val first = registry()
        val raw = ProfileYaml.serialize(testProfileDocument(facts = facts))
        val preview = first.preview(raw)
        assertTrue(preview.issues.toString(), preview.compatible)
        assertTrue(first.importProfile(raw, preview.previewToken!!) is ProfileMutation.Success)
        val ref = preview.summary!!.ref
        assertTrue(first.select(ProfileSelection.Pinned(ref), first.status().catalogRevision) is ProfileMutation.Success)
        assertEquals("pinned, active from the next start", ProfileSelection.Pinned(ref), first.status().selection)

        val captured = verifiedCapture()
        assertTrue("the verified vault carries the pinned revision: ${captured.keys}", "${ref.id}/${ref.revision}.yaml" in captured)

        assertTrue(imported.deleteRecursively())
        EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, requireNotNull(ConfigVault.newestValid(vaultDir)).profiles)

        // The service resolves its profile at start; a missing pin falls back to the generic profile.
        val recovered = registry().resolveForStartup()
        assertEquals("the recovered panel starts on its pin, not the fallback: ${recovered.issues}", ref, recovered.summary.ref)
    }

    /** The vault's existing per-profile bound applies to revisions as it did to flat files (256 KiB). */
    @Test fun aRevisionAboveTheVaultBoundStaysOutOfTheCapture() {
        File(imported, "custom/big.yaml").apply { parentFile!!.mkdirs(); writeText("x".repeat(256 * 1024 + 1)) }
        File(imported, "custom/small.yaml").writeText("small")
        assertEquals(setOf("custom/small.yaml"), EntityCatalogStorePreOpen.vaultedProfiles(directory).keys)
    }

    @Test fun aRestoreNeverReplacesAProfileStillOnDiskAndNeverLeavesTheImportedDirectory() {
        val kept = File(imported, "custom/aa.yaml").apply { parentFile!!.mkdirs(); writeText("current") }
        EntityCatalogStorePreOpen.restoreVaultedProfiles(
            directory,
            mapOf("custom/aa.yaml" to "vaulted", "../escaped.yaml" to "x", "custom/../../escaped2.yaml" to "x"),
        )
        assertEquals("current", kept.readText())
        assertFalse(File(directory, "device-profiles/escaped.yaml").exists())
        assertFalse(File(directory, "escaped2.yaml").exists())
    }
}
