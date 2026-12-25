package io.panelassistant.android.device.profile

import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.EntityCatalogStorePreOpen
import io.panelassistant.android.persistence.ConfigVault
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Invariant: a configuration vault that verifies carries every imported profile revision the panel holds,
 * so a recovery from that vault alone resolves the pinned custom revision again; a capture that cannot
 * read them all fails rather than verifying a partial set. A restore creates each profile whole or not at
 * all, only inside the imported directory, never over a file already there, and a failed one is retried
 * by the next restore. Excludes revisions over the vault's size limit, which it never carried.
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

    /** A persistence whose write lands half the bytes and then fails, as a power cut or full disk would. */
    private object TornWrites : DurableFiles by DeviceFiles {
        override fun writeAndSync(file: java.io.File, bytes: ByteArray) {
            file.writeBytes(bytes.copyOf(bytes.size / 2))
            throw IOException("write interrupted")
        }
    }

    @Test fun anInterruptedRestoreLeavesNoTornProfileAndTheNextRestoreRecoversThePin() {
        val first = registry()
        val raw = ProfileYaml.serialize(testProfileDocument(facts = facts))
        val preview = first.preview(raw)
        assertTrue(first.importProfile(raw, preview.previewToken!!) is ProfileMutation.Success)
        val ref = preview.summary!!.ref
        assertTrue(first.select(ProfileSelection.Pinned(ref), first.status().catalogRevision) is ProfileMutation.Success)
        verifiedCapture()
        assertTrue(imported.deleteRecursively())
        val vaulted = requireNotNull(ConfigVault.newestValid(vaultDir)).profiles
        val name = "${ref.id}/${ref.revision}.yaml"

        assertEquals(listOf(name), EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, vaulted, TornWrites))
        val idDir = File(imported, ref.id)
        assertEquals("nothing torn or staged occupies the name", emptyList<String>(), idDir.list().orEmpty().toList())

        assertEquals(emptyList<String>(), EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, vaulted))
        val recovered = registry().resolveForStartup()
        assertEquals("the retry recovers the pin: ${recovered.issues}", ref, recovered.summary.ref)
    }

    @Test fun aCaptureThatCannotListTheImportedDirectoryFailsRatherThanVerifyingNothing() {
        File(directory, "device-profiles").mkdirs()
        imported.writeText("not a directory")
        val read = runCatching { EntityCatalogStorePreOpen.vaultedProfiles(directory) }
        assertTrue("an unreadable directory is a failure, not an empty set: $read", read.exceptionOrNull() is IOException)
    }

    @Test fun aRestoreNeverFollowsALinkedProfileDirectoryOutOfTheImportedDirectory() {
        val outside = File(directory, "outside").apply { mkdirs() }
        File(outside, "foreign.yaml").writeText("not a profile of this panel")
        imported.mkdirs()
        Files.createSymbolicLink(File(imported, "custom").toPath(), outside.toPath())
        assertEquals(
            listOf("custom/aa.yaml"),
            EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, mapOf("custom/aa.yaml" to "vaulted")),
        )
        assertEquals(listOf("foreign.yaml"), outside.list().orEmpty().toList())
        assertEquals("the capture does not follow it either", emptyMap<String, String>(), EntityCatalogStorePreOpen.vaultedProfiles(directory))
    }

    @Test fun aProfileReadFailureWritesNoGenerationThatWouldMaskACompleteOne() {
        File(imported, "custom/aa.yaml").apply { parentFile!!.mkdirs(); writeText("kept") }
        assertTrue(EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 1000L) != null)
        assertTrue(imported.deleteRecursively())
        imported.writeText("not a directory")
        assertEquals(null, EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 2000L))
        assertEquals(mapOf("custom/aa.yaml" to "kept"), requireNotNull(ConfigVault.newestValid(vaultDir)).profiles)
    }

    /** The vault's existing per-profile bound applies to revisions as it did to flat files (256 KiB). */
    /**
     * A directory that lists but whose entries cannot be looked up (a read-only directory without search
     * permission, EACCES per entry): the capture fails rather than leaving them out, so no generation masks the
     * complete one. Over each level an entry can sit at: a revision inside an id directory, a flat file, the id
     * directory itself. CaptureMetadataWitness (evidence) drops the permission for real through both writers.
     */
    @Test fun anEntryThatCannotBeLookedUpFailsTheCaptureAndTheCompleteGenerationStaysNewest() {
        File(imported, "custom/aa.yaml").apply { parentFile!!.mkdirs(); writeText("kept") }
        File(imported, "flat.yaml").writeText("flat")
        assertTrue(EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 1000L) != null)
        val complete = requireNotNull(ConfigVault.newestValid(vaultDir)).profiles
        assertEquals(setOf("custom/aa.yaml", "flat.yaml"), complete.keys)
        for (unreadable in listOf(File(imported, "custom/aa.yaml"), File(imported, "flat.yaml"), File(imported, "custom"))) {
            val lookup: (java.nio.file.Path) -> java.nio.file.attribute.BasicFileAttributes = { path ->
                if (path == unreadable.toPath()) throw java.nio.file.AccessDeniedException(path.toString())
                Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }
            assertEquals(unreadable.name, null, EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 2000L, lookup))
            assertEquals(unreadable.name, complete, requireNotNull(ConfigVault.newestValid(vaultDir)).profiles)
        }
    }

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
        // Hidden names are staging files, never profiles: a restore does not create one, a capture skips one.
        assertEquals(
            listOf("custom/.aa.yaml"),
            EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, mapOf("custom/.aa.yaml" to "vaulted")),
        )
        assertFalse(File(imported, "custom/.aa.yaml").exists())
        File(imported, ".flat.yaml.1.tmp").writeText("staging")
        assertEquals(setOf("custom/aa.yaml"), EntityCatalogStorePreOpen.vaultedProfiles(directory).keys)
        assertFalse(File(directory, "device-profiles/escaped.yaml").exists())
        assertFalse(File(directory, "escaped2.yaml").exists())
    }

    private fun importAndPin(): ProfileRef {
        val first = registry()
        val raw = ProfileYaml.serialize(testProfileDocument(facts = facts))
        val preview = first.preview(raw)
        assertTrue(first.importProfile(raw, preview.previewToken!!) is ProfileMutation.Success)
        val ref = preview.summary!!.ref
        assertTrue(first.select(ProfileSelection.Pinned(ref), first.status().catalogRevision) is ProfileMutation.Success)
        return ref
    }

    /** The database's own open runs this retry; ConfigVaultRecoveryTest (on device) reopens the real one. */
    @Test fun aProfileTheRestoreOwedIsPutBackByTheNextOpenAndThePinResolves() {
        val ref = importAndPin()
        verifiedCapture()
        assertTrue(imported.deleteRecursively())
        val vaulted = requireNotNull(ConfigVault.newestValid(vaultDir)).profiles
        assertTrue(EntityCatalogStorePreOpen.markProfileRestorePending(directory, vaulted.keys))
        val blocker = File(imported, ref.id).apply { parentFile!!.mkdirs(); writeText("in the way") }
        assertEquals(vaulted.keys.toList(), EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, vaulted))

        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        assertTrue("still owed while the name is blocked", EntityCatalogStorePreOpen.profileRestorePending(directory))
        assertTrue(EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 3000L) != null)
        val written = requireNotNull(ConfigVault.newestValid(vaultDir)).profiles
        assertEquals("a generation written while profiles are owed still carries them", vaulted, written.filterKeys { it in vaulted })

        assertTrue(blocker.delete())
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        assertFalse(EntityCatalogStorePreOpen.profileRestorePending(directory))
        val recovered = registry().resolveForStartup()
        assertEquals("the reopened panel starts on its pin: ${recovered.issues}", ref, recovered.summary.ref)
        assertEquals(emptyMap<String, String>(), EntityCatalogStorePreOpen.owedProfiles(directory))
    }

    /**
     * The live retry and an import of the same revision hold one placement lock between their check and their rename,
     * so an import reported as stored keeps its bytes even when the vault holds other bytes under that name (the
     * capture does not check that a file's bytes match its name). The import starts where an unlocked one would win.
     */
    @Test fun theLiveRetryNeverReplacesAnImportThatLandsWhileItPlacesTheSameRevision() {
        val ref = importAndPin()
        val name = "${ref.id}/${ref.revision}.yaml"
        val current = File(imported, name).readText()
        File(imported, name).writeText("$current\n# not the bytes this name stands for\n")
        verifiedCapture()
        assertTrue(imported.deleteRecursively())
        assertTrue(EntityCatalogStorePreOpen.markProfileRestorePending(directory, setOf(name)))

        val importer = registry()
        val preview = importer.preview(current)
        var result: ProfileMutation? = null
        val thread = Thread { result = importer.importProfile(current, preview.previewToken!!) }
        val racing = object : DurableFiles by DeviceFiles {
            override fun atomicRename(source: File, target: File): Boolean {
                if (target == File(imported, name) && thread.state == Thread.State.NEW) {
                    thread.start()
                    thread.join(1_000)
                }
                return DeviceFiles.atomicRename(source, target)
            }
        }
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory, racing)
        thread.join(10_000)
        assertFalse("the import finished", thread.isAlive)
        val onDisk = File(imported, name).readText()
        assertTrue(
            "an import reported as stored keeps its bytes (result=$result)",
            result !is ProfileMutation.Success || onDisk == current,
        )
    }

    private val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe")
        .apply { isAccessible = true }.get(null) as sun.misc.Unsafe

    /** The database's real open callback, on a store allocated as the platform would hand it one. */
    private fun openStore(withContext: Boolean = true) {
        val store = unsafe.allocateInstance(EntityCatalogStore::class.java) as EntityCatalogStore
        if (withContext) {
            val context = object : ContextWrapper(null) { override fun getFilesDir(): File = directory }
            unsafe.putObject(store, unsafe.objectFieldOffset(EntityCatalogStore::class.java.getDeclaredField("appContext")), context)
        }
        store.onOpen(unsafe.allocateInstance(SQLiteDatabase::class.java) as SQLiteDatabase)
    }

    @Test fun theDatabaseOpenPutsBackWhatTheRestoreOwed() {
        val ref = importAndPin()
        verifiedCapture()
        assertTrue(imported.deleteRecursively())
        assertTrue(EntityCatalogStorePreOpen.markProfileRestorePending(directory, requireNotNull(ConfigVault.newestValid(vaultDir)).profiles.keys))
        openStore(withContext = false) // a store without its context opens as before and retries nothing
        assertTrue(EntityCatalogStorePreOpen.profileRestorePending(directory))
        openStore()
        assertFalse(EntityCatalogStorePreOpen.profileRestorePending(directory))
        val recovered = registry().resolveForStartup()
        assertEquals("the opened panel starts on its pin: ${recovered.issues}", ref, recovered.summary.ref)
    }

    @Test fun aProfileStaysOwedWhileItsCopyCannotBeReadJustNow() {
        val name = "one/aa.yaml"
        val copy = checkNotNull(ConfigVault.write(vaultDir, ConfigVault.Export(listOf(row), mapOf(name to "first")), 1000L))
        val bytes = copy.readBytes()
        assertTrue(EntityCatalogStorePreOpen.markProfileRestorePending(directory, listOf(name)))
        RandomAccessFile(copy, "rw").use { it.setLength(3L shl 30) }
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        copy.writeBytes(bytes)
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        assertEquals("first", File(imported, name).readText())
    }

    @Test fun aProfilePutBackIsNoLongerOwedSoDeletingItLaterSticks() {
        val one = "one/aa.yaml"
        val two = "two/bb.yaml"
        assertTrue(ConfigVault.write(vaultDir, ConfigVault.Export(listOf(row), mapOf(one to "first", two to "second")), 1000L) != null)
        assertTrue(EntityCatalogStorePreOpen.markProfileRestorePending(directory, listOf(one, two)))
        val blocker = File(imported, "two").apply { parentFile!!.mkdirs(); writeText("in the way") }
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        assertEquals(mapOf(two to "second"), EntityCatalogStorePreOpen.owedProfiles(directory))

        assertTrue("the owner deletes the restored profile", File(imported, one).delete())
        assertTrue(blocker.delete())
        EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
        assertFalse("the deleted profile stays deleted", File(imported, one).exists())
        assertEquals("second", File(imported, two).readText())
        assertTrue(EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 2000L) != null)
        assertEquals(setOf(two), requireNotNull(ConfigVault.newestValid(vaultDir)).profiles.keys)
    }

    /** Refuses to put the owed record in place, as a full or unwritable vault directory would. */
    private object UnrecordableDebt : DurableFiles by DeviceFiles {
        override fun atomicRename(source: File, target: File) =
            target.name != "profile-restore-pending" && DeviceFiles.atomicRename(source, target)
    }

    /**
     * The restore's own ordering around its row commit, over each way the record and the profile write can fail:
     * the rows commit only once the profile is back or recorded as owed. When neither holds, nothing commits and
     * the creation fails, so the next open restores again (ConfigVaultRecoveryTest reopens the real one on device).
     */
    @Test fun restoredRowsCommitOnlyOnceEveryProfileIsBackOrRecordedAsOwed() {
        val profile = "community.custom/aa.yaml"
        val vaulted = mapOf(profile to "id: community.custom")
        // How the profile's name is obstructed: not at all, by a file where its directory goes, by a directory at its own name.
        for (recordFails in listOf(false, true)) for (obstruction in listOf(null, "file for its directory", "directory at its name")) {
            val profileBlocked = obstruction != null
            val case = "record fails=$recordFails, obstruction=$obstruction"
            directory.deleteRecursively()
            assertTrue(ConfigVault.write(vaultDir, ConfigVault.Export(listOf(row), vaulted), 1000L) != null)
            val blocker = when (obstruction) {
                "file for its directory" -> File(imported, "community.custom").apply { parentFile!!.mkdirs(); writeText("in the way") }
                "directory at its name" -> File(imported, profile).apply { assertTrue(mkdirs()) }
                else -> null
            }
            val persistence = if (recordFails) UnrecordableDebt else DeviceFiles
            var committed = false
            val outcome = runCatching {
                EntityCatalogStorePreOpen.restoreProfilesAroundRows(directory, vaulted, persistence) { committed = true }
            }
            if (recordFails && profileBlocked) {
                assertTrue("$case: the creation fails", outcome.exceptionOrNull() is EntityCatalogStorePreOpen.ProfileRecoveryUnrecorded)
                assertFalse("$case: no rows commit", committed)
                assertTrue("$case: the obstruction is kept", blocker!!.exists())
                assertTrue(blocker.delete())
                // The next open creates the database again and restores from the same vault.
                assertEquals(emptyList<String>(), EntityCatalogStorePreOpen.restoreProfilesAroundRows(directory, vaulted, persistence) { committed = true })
                assertTrue("$case: the retried creation commits", committed)
            } else {
                assertTrue("$case: the rows commit", committed)
                assertEquals("$case: owed", if (profileBlocked) listOf(profile) else emptyList(), outcome.getOrThrow())
                assertEquals("$case: the record stands only while owed", profileBlocked, EntityCatalogStorePreOpen.profileRestorePending(directory))
                if (profileBlocked) {
                    assertTrue("$case: the obstruction is kept", blocker!!.exists())
                    assertTrue(blocker.delete())
                    EntityCatalogStorePreOpen.retryPendingProfileRestore(directory)
                }
            }
            assertEquals("$case: the profile is back", "id: community.custom", File(imported, profile).readText())
        }
    }

    @Test fun aLookupThatCannotTellWhetherProfilesExistWritesNoGeneration() {
        // A link to itself: the imported directory can be neither found nor ruled out.
        val profiles = File(directory, "device-profiles")
        Files.createSymbolicLink(profiles.toPath(), profiles.toPath())
        assertTrue(runCatching { EntityCatalogStorePreOpen.vaultedProfiles(directory) }.exceptionOrNull() is IOException)
        assertEquals(null, EntityCatalogStorePreOpen.vaultGeneration(directory, listOf(row), 1000L))
        assertEquals(null, ConfigVault.newestValid(vaultDir))
    }

    @Test fun aRestoreCreatesNothingThroughALinkedAncestor() {
        val outside = File(directory, "outside").apply { mkdirs() }
        Files.createSymbolicLink(File(directory, "device-profiles").toPath(), outside.toPath())
        assertEquals(
            listOf("custom/aa.yaml"),
            EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, mapOf("custom/aa.yaml" to "vaulted")),
        )
        assertEquals("nothing was created outside", emptyList<String>(), outside.list().orEmpty().toList())
    }

    private class Recording : DurableFiles by DeviceFiles {
        val created = mutableListOf<File>()
        val synced = mutableListOf<File>()
        override fun createDirectory(directory: File) = DeviceFiles.createDirectory(directory).also { created += directory }
        override fun syncDirectory(directory: File) { DeviceFiles.syncDirectory(directory); synced += directory }
    }

    @Test fun eachDirectoryARestoreCreatesIsSyncedIntoItsParent() {
        val recording = Recording()
        assertEquals(emptyList<String>(), EntityCatalogStorePreOpen.restoreVaultedProfiles(directory, mapOf("custom/aa.yaml" to "vaulted"), recording))
        val idDir = File(imported, "custom")
        assertEquals(listOf(File(directory, "device-profiles"), imported, idDir), recording.created)
        for (created in recording.created) assertTrue("${created.name}'s entry synced", created.parentFile in recording.synced)
        assertTrue("the profile's entry synced", idDir in recording.synced)
    }
}
