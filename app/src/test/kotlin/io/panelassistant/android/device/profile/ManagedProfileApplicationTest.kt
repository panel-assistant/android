package io.panelassistant.android.device.profile

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageRequest
import io.panelassistant.android.ManageTable
import io.panelassistant.android.http.ProfileRouteDependencies
import io.panelassistant.android.http.profileRoutes
import io.panelassistant.android.http.registerManagedProfileOperations
import io.panelassistant.android.testsupport.scratchDirectory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class ManagedProfileApplicationTest {
    private val facts = DeviceFacts("test-panel", "test-device", "fw-1")

    @Test fun `managed status reports the native automatic winner while a custom pin is loaded`() = testApplication {
        val directory = scratchDirectory("managed-profile-automatic").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val portal = DeviceFacts("portal", "omni", "")
            fun registry() = RuntimeProfileRegistry(directory, preferences, BundledProfileFixtures::rawByName, portal, "1.1.0", { 0L })
            var owner = registry()
            val automatic = owner.resolveForStartup().summary.ref
            assertEquals("meta-portal-10-gen2", automatic.id)
            assertTrue(owner.markStartupHealthy(automatic))
            assertEquals(
                setOf("meta-portal", "meta-portal-10-gen2"),
                owner.list().filter { it.matchesThisDevice && it.ref.id.startsWith("meta-portal") }.map { it.ref.id }.toSet(),
            )

            var restarts = 0
            suspend fun request(operation: String, args: JSONObject = JSONObject()): JSONObject {
                val table = ManageTable()
                val dependencies = ProfileRouteDependencies(owner, requestRestart = { restarts++; true })
                registerManagedProfileOperations(table, owner, dependencies)
                return table[operation]!!.handler.handle(ManageRequest(operation, args, CommandOrigin.panelAssistant(), null)).result as JSONObject
            }

            val custom = testProfileDocument(facts = portal)
            val raw = ProfileYaml.serialize(custom)
            val accepted = request("profiles.managed_apply", JSONObject()
                .put("assignment_id", "installation:portal")
                .put("intent_id", "a".repeat(64))
                .put("sequence", 1)
                .put("body", raw))
            assertEquals("pending", accepted.getJSONObject("receipt").getString("state"))
            owner = registry()
            val pinned = owner.resolveForStartup()
            assertTrue(owner.markActivationHealthy(pinned.activationGeneration!!))
            owner = registry()

            val response = request("profiles.managed_status")
            val status = response.getJSONObject("status")
            val receipt = response.getJSONObject("receipt")
            assertEquals("applied", receipt.getString("state"))
            val selection = status.getJSONObject("selection")
            assertEquals("pinned", selection.getString("mode"))
            fun assertRef(expected: ProfileRef, actual: JSONObject?) {
                assertEquals(expected.id, actual?.getString("id"))
                assertEquals(expected.revision, actual?.getString("revision"))
            }
            val pinRef = ProfileRef(custom.id, ProfileYaml.sha256(raw))
            assertRef(pinRef, selection.getJSONObject("ref"))
            assertRef(pinRef, status.getJSONObject("active").getJSONObject("ref"))
            assertRef(pinRef, receipt.getJSONObject("ref"))
            assertEquals(1, restarts)

            assertRef(automatic, status.optJSONObject("automatic_ref"))

            application { routing { profileRoutes(ProfileRouteDependencies(owner)) } }
            val catalogue = JSONObject(client.get("/profiles").bodyAsText())
            assertRef(automatic, catalogue.getJSONObject("automatic_ref"))
            val catalogueSelection = catalogue.getJSONObject("selection")
            assertEquals("pinned", catalogueSelection.getString("mode"))
            assertRef(pinRef, catalogueSelection.getJSONObject("ref"))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `service dispatcher persists intent and only startup health proves applied across restart`() = runBlocking {
        val directory = scratchDirectory("managed-profile").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            var owner = registry()
            owner.resolveForStartup().also { owner.markStartupHealthy(it.summary.ref) }
            var restarts = 0
            fun table(): ManageTable = ManageTable().also {
                registerManagedProfileOperations(it, owner, ProfileRouteDependencies(owner, requestRestart = { restarts++; true }))
            }
            val raw = ProfileYaml.serialize(testProfileDocument())
            val args = JSONObject().put("assignment_id", "installation:panel").put("intent_id", "a".repeat(64))
                .put("sequence", 1).put("body", raw)
            suspend fun apply(arguments: JSONObject = args, origin: CommandOrigin = CommandOrigin.panelAssistant()) =
                table()["profiles.managed_apply"]!!.handler.handle(ManageRequest("profiles.managed_apply", arguments, origin, null))
            val accepted = apply().result as JSONObject
            assertEquals("pending", accepted.getJSONObject("receipt").getString("state"))
            assertEquals(1, restarts)
            apply()
            assertEquals(1, restarts)
            owner = registry()
            val startup = owner.resolveForStartup()
            assertEquals("applying", owner.managedStatus().receipt!!.state)
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            owner = registry()
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            apply()
            assertEquals(1, restarts)
            assertEquals("applied", owner.managedApply("installation:panel", "b".repeat(64), 2,
                raw, null, { true }, { true }, { restarts++; true }).receipt!!.state)
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            assertEquals(1, restarts)
            val bundledApply = owner.managedApply("installation:panel", "c".repeat(64), 3,
                bundled.getValue("generic.yaml"), null, { true }, { true }, { restarts++; true })
            assertEquals("pending", bundledApply.receipt!!.state)
            assertEquals(ProfileOrigin.BUNDLED, owner.list().single { it.ref == bundledApply.receipt.ref }.origin)
            assertEquals(2, restarts)
            assertEquals("stale-intent", (apply(JSONObject(args.toString()).put("intent_id", "b".repeat(64))).result as JSONObject).getString("error"))
            assertEquals("refused", apply(origin = CommandOrigin.user("admin")).outcome)
            assertEquals("expired", (apply(JSONObject(args.toString()).put("sequence", 2), CommandOrigin.panelAssistant().withManagedProfileAdmission { false }).result as JSONObject).getString("error"))
            assertEquals(3L, owner.managedStatus().receipt!!.sequence)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `managed following retains recovery revisions across many updates`() {
        val directory = scratchDirectory("managed-profile-retention").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            var owner = registry()
            owner.resolveForStartup().also { owner.markStartupHealthy(it.summary.ref) }
            val document = testProfileDocument()
            val otherBody = ProfileYaml.serialize(document.copy(id = "unrelated-profile"))
            val otherPreview = owner.preview(otherBody)
            assertTrue(owner.importProfile(otherBody, otherPreview.previewToken!!) is ProfileMutation.Success)
            val otherRef = otherPreview.summary!!.ref
            var previous: ProfileRef? = null

            for (sequence in 1L..18L) {
                if (sequence == 18L) {
                    // Earlier versions could leave a full catalog on disk for the same profile.
                    val retainedCount = owner.exportBackup().revisions.count { it.ref.id == document.id }
                    repeat(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID - retainedCount) { index ->
                        val old = ProfileYaml.serialize(document.copy(version = "0.9.$index"))
                        assertTrue(owner.importProfile(old, owner.preview(old).previewToken!!) is ProfileMutation.Success)
                    }
                    assertEquals(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID,
                        owner.exportBackup().revisions.count { it.ref.id == document.id })
                    owner = registry()
                    owner.resolveForStartup().also { assertTrue(owner.markStartupHealthy(it.summary.ref)) }
                }
                val raw = ProfileYaml.serialize(document.copy(version = "1.0.$sequence"))
                val result = owner.managedApply("installation:panel", sequence.toString(16).padStart(64, '0'),
                    sequence, raw, null, { true }, { true }, { true })
                assertEquals("revision $sequence: ${result.error}", "pending", result.receipt!!.state)
                val ref = requireNotNull(result.receipt.ref)
                previous?.let {
                    assertEquals(ProfileSelection.Pinned(it), result.status.activation.previous)
                    assertNotNull(owner.exportProfile(it))
                }
                (result.status.lastKnownGood as? ProfileSelection.Pinned)?.let {
                    assertNotNull(owner.exportProfile(it.ref))
                }
                owner = registry()
                val startup = owner.resolveForStartup()
                assertEquals(ref, startup.summary.ref)
                assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
                assertEquals("applied", owner.managedStatus().receipt!!.state)
                previous?.let {
                    assertEquals(ProfileSelection.Pinned(it), owner.status().lastKnownGood)
                    assertNotNull(owner.exportProfile(it))
                }
                previous = ref
            }

            assertTrue(owner.exportBackup().revisions.count { it.ref.id == document.id } <= 3)
            assertEquals(otherBody, owner.exportProfile(otherRef))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `failed native startup rolls back and repeated failed intent never restarts`() {
        val directory = scratchDirectory("managed-profile-rollback").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            var owner = registry()
            owner.resolveForStartup().also { owner.markStartupHealthy(it.summary.ref) }
            var restarts = 0
            val body = ProfileYaml.serialize(testProfileDocument())
            val local = importLocally(owner, ProfileYaml.serialize(testProfileDocument(version = "0.9.0")))
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1, body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry(); owner.resolveForStartup()
            owner = registry(); val fallback = owner.resolveForStartup()
            assertEquals("generic", fallback.summary.ref.id)
            assertEquals("rolled_back", owner.managedStatus().receipt!!.state)
            assertFalse(apply().ok)
            assertEquals(1, restarts)
            assertEquals("generic", owner.status().active!!.ref.id)
            assertLocalRevisions(directory, registry(), mapOf(local))
        } finally { directory.deleteRecursively() }
    }

    @Test fun `a device mismatch at the legacy quota preserves manual revisions until a healthy apply`() {
        withLegacyCatalog(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID) { directory, registry, prior ->
            val wrongDevice = facts.copy(model = "other-device")
            var owner = registry()
            repeat(3) { index ->
                val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.$index", facts = wrongDevice))
                assertTrue(owner.preview(body).compatible)
                val rejected = owner.managedApply("installation:panel", "$index".repeat(64), index + 1L,
                    body, null, { true }, { true }, { error("A mismatched profile cannot restart the app") })
                assertEquals("activation-device-mismatch", rejected.error)
                assertEquals("rejected", rejected.receipt!!.state)
                owner = registry()
                assertEquals(rejected.receipt, owner.managedStatus().receipt)
                assertLocalRevisions(directory, owner, prior)
                assertEquals(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID, owner.exportBackup().revisions.size)
            }

            val body = ProfileYaml.serialize(testProfileDocument(version = "3.0.0"))
            val accepted = owner.managedApply("installation:panel", "a".repeat(64), 4,
                body, null, { true }, { true }, { true })
            assertEquals("pending", accepted.receipt!!.state)
            owner = registry()
            val startup = owner.resolveForStartup()
            assertEquals(accepted.receipt.ref, startup.summary.ref)
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            owner = registry()
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            assertEquals(body, owner.exportProfile(startup.summary.ref))
            assertTrue(owner.exportBackup().revisions.size < ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID)
        }
    }

    @Test fun `pending managed apply at the global quota keeps unrelated revisions visible across restarts`() {
        val directory = scratchDirectory("managed-profile-global-quota").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            val targetId = "legacy-profile-0"
            // Leave each ID below its own quota; only the shared catalogue limit may bind.
            val profileCount = ProfileMetadata.MAX_IMPORTED_REVISIONS / ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID + 1
            val prior = (0 until ProfileMetadata.MAX_IMPORTED_REVISIONS).associate { index ->
                val id = "legacy-profile-${index % profileCount}"
                val raw = ProfileYaml.serialize(testProfileDocument(id = id, version = "0.9.$index"))
                val ref = ProfileRef(id, ProfileYaml.sha256(raw))
                val file = importedFile(directory, ref)
                file.parentFile.mkdirs()
                file.writeText(raw)
                ref to raw
            }
            val unrelated = prior.filterKeys { it.id != targetId }
            var owner = registry()
            owner.resolveForStartup().also { assertTrue(owner.markStartupHealthy(it.summary.ref)) }
            assertEquals(prior.keys, owner.list().filter { it.origin == ProfileOrigin.IMPORTED }.map { it.ref }.toSet())
            assertLocalRevisions(directory, owner, prior)

            val body = ProfileYaml.serialize(testProfileDocument(id = targetId, version = "2.0.0"))
            val accepted = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { true })
            assertEquals("pending", accepted.receipt!!.state)
            val candidate = requireNotNull(accepted.receipt.ref)
            fun assertPendingInventory(registry: RuntimeProfileRegistry) {
                assertEquals("pending", registry.managedStatus().receipt!!.state)
                val visible = registry.list().map { it.ref }.toSet()
                assertEquals(emptySet<ProfileRef>(), unrelated.keys - visible)
                assertLocalRevisions(directory, registry, unrelated + (candidate to body))
            }
            assertPendingInventory(owner)
            owner = registry()
            assertPendingInventory(owner)

            assertEquals(candidate, owner.resolveForStartup().summary.ref)
            owner = registry()
            assertEquals("generic", owner.resolveForStartup().summary.ref.id)
            assertEquals("rolled_back", owner.managedStatus().receipt!!.state)
            assertEquals(prior.keys, owner.list().filter { it.origin == ProfileOrigin.IMPORTED }.map { it.ref }.toSet())
            assertLocalRevisions(directory, owner, prior)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `failed managed revision write leaves the unreferenced manual bytes intact`() {
        var failWrite = false
        val persistence = object : ProfileRevisionPersistence by FileProfileRevisionPersistence {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                if (failWrite) throw IOException("test failed revision write")
                FileProfileRevisionPersistence.writeAndSync(file, bytes)
            }
        }
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            val owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            failWrite = true
            val rejected = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { error("A failed write cannot restart the app") })
            assertEquals("profile-store-failed", rejected.error)
            assertEquals("rejected", rejected.receipt!!.state)
            assertLocalRevisions(directory, registry(), prior)
        }
    }

    @Test fun `admission lost while writing a managed revision preserves unreferenced manual bytes`() {
        val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
        var admitted = true
        val persistence = object : ProfileRevisionPersistence by FileProfileRevisionPersistence {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                FileProfileRevisionPersistence.writeAndSync(file, bytes)
                if (bytes.contentEquals(body.toByteArray(Charsets.UTF_8))) admitted = false
            }
        }
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            val owner = registry()
            val rejected = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { admitted }, { true }, { error("An expired operation cannot restart the app") })
            assertFalse(admitted)
            assertEquals("expired", rejected.error)
            assertEquals("rejected", rejected.receipt!!.state)
            assertLocalRevisions(directory, registry(), prior)
        }
    }

    @Test fun `refused managed restart preserves the prior local revisions and selection`() {
        withLegacyCatalog { directory, registry, prior ->
            val owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val active = owner.status().active!!.ref
            val rejected = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { false })
            assertEquals("rolled_back", rejected.receipt!!.state)
            val reloaded = registry()
            assertEquals(active, reloaded.resolveForStartup().summary.ref)
            assertEquals("rolled_back", reloaded.managedStatus().receipt!!.state)
            assertLocalRevisions(directory, reloaded, prior)
        }
    }

    @Test fun `interrupted managed writes recover the full legacy catalog across retries`() {
        val interrupted = Error("test process interruption after managed write")
        var interruptAfterWriteOf: String? = null
        var candidateWritten = false
        val persistence = object : ProfileRevisionPersistence by FileProfileRevisionPersistence {
            override fun writeAndSync(file: File, bytes: ByteArray) {
                FileProfileRevisionPersistence.writeAndSync(file, bytes)
                if (bytes.toString(Charsets.UTF_8) == interruptAfterWriteOf) candidateWritten = true
            }
        }
        withLegacyCatalog(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID, persistence) { directory, registry, prior ->
            var owner = registry()
            var restarts = 0
            repeat(3) { index ->
                val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.$index"))
                val ref = owner.preview(body).summary!!.ref
                interruptAfterWriteOf = body
                candidateWritten = false
                fun apply(admit: () -> Boolean) = owner.managedApply("installation:panel", "$index".repeat(64), index + 1L,
                    body, null, admit, { true }, { restarts++; true })
                val attempt = runCatching { apply { if (candidateWritten) throw interrupted else true } }
                assertSame(interrupted, attempt.exceptionOrNull())

                owner = registry()
                assertEquals("generic", owner.resolveForStartup().summary.ref.id)
                val settled = owner.managedStatus().receipt!!
                assertEquals("rejected", settled.state)
                assertEquals("interrupted-before-activation", settled.error)
                assertEquals(settled, apply { true }.receipt)
                assertFalse(importedFile(directory, ref).exists())
                assertLocalRevisions(directory, owner, prior)
                assertEquals(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID, owner.exportBackup().revisions.size)
            }
            assertEquals(0, restarts)
        }
    }

    @Test fun `cleanup retried after healthy activation preserves a newer local import`() {
        var blockedFiles = emptySet<String>()
        val persistence = object : ProfileRevisionPersistence by FileProfileRevisionPersistence {
            override fun delete(file: File): Boolean =
                file.name !in blockedFiles && FileProfileRevisionPersistence.delete(file)
        }
        withLegacyCatalog(revisions = 2, persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            var restarts = 0
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry()
            val startup = owner.resolveForStartup()
            blockedFiles = prior.keys.map { importedFile(directory, it).name }.toSet()
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            assertEquals("applied", owner.managedStatus().receipt!!.state)

            owner = registry()
            assertEquals(startup.summary.ref, owner.resolveForStartup().summary.ref)
            assertLocalRevisions(directory, owner, prior)
            val later = importLocally(owner, ProfileYaml.serialize(testProfileDocument(version = "3.0.0")))
            blockedFiles = emptySet()
            assertEquals("applied", apply().receipt!!.state)
            assertEquals(1, restarts)

            owner = registry()
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            assertLocalRevisions(directory, owner, mapOf(later, startup.summary.ref to body))
            prior.keys.forEach { ref ->
                assertFalse(importedFile(directory, ref).exists())
                assertNull(owner.exportProfile(ref))
            }
        }
    }

    @Test fun `cleanup sync failure preserves a manually reimported revision and allows the next intent to retry`() {
        var blockedDirectory: File? = null
        var failedSyncs = 0
        val persistence = object : ProfileRevisionPersistence by FileProfileRevisionPersistence {
            override fun syncDirectory(directory: File) {
                if (directory == blockedDirectory) {
                    failedSyncs++
                    throw IOException("test failed sync after revision unlink")
                }
                FileProfileRevisionPersistence.syncDirectory(directory)
            }
        }
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            val (original, originalBody) = prior.entries.single()
            var owner = registry()
            var restarts = 0
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val nextBody = ProfileYaml.serialize(testProfileDocument(id = "next-profile"))
            fun apply(sequence: Long, raw: String) = owner.managedApply("installation:panel", sequence.toString().repeat(64),
                sequence, raw, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply(1, body).receipt!!.state)
            owner = registry()
            val startup = owner.resolveForStartup()
            val originalFile = importedFile(directory, original)
            blockedDirectory = originalFile.parentFile
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            assertEquals(1, failedSyncs)
            assertFalse(originalFile.exists())

            owner = registry()
            val revision = owner.status().catalogRevision
            repeat(3) {
                val status = owner.managedStatus()
                assertEquals("applied", status.receipt!!.state)
                assertEquals(revision, status.status.catalogRevision)
                assertEquals(revision, owner.status().catalogRevision)
            }
            assertEquals("managed-import-busy", apply(2, nextBody).error)
            assertEquals(1L, owner.managedStatus().receipt!!.sequence)
            assertEquals(1, restarts)

            blockedDirectory = null
            assertEquals(original, importLocally(owner, originalBody).first)
            assertLocalRevisions(directory, registry(), prior)
            assertEquals("applied", apply(1, body).receipt!!.state)
            assertLocalRevisions(directory, registry(), prior)
            assertEquals("pending", apply(2, nextBody).receipt!!.state)
            assertEquals(2, restarts)
        }
    }

    @Test fun `manual import retains identical bytes after rejected managed cleanup retries`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0", facts = facts.copy(model = "other-device")))
            val ref = owner.preview(body).summary!!.ref
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { error("A mismatched profile cannot restart the app") })
            val rejected = apply().receipt!!
            assertEquals("rejected", rejected.state)
            assertEquals("activation-device-mismatch", rejected.error)
            assertEquals(body, file.readText())

            owner = registry()
            persistence.blocked = emptySet()
            assertEquals(ref to body, importLocally(owner, body))
            assertEquals(rejected.toJson().toString(), apply().receipt!!.toJson().toString())

            owner = registry()
            assertEquals("generic", owner.resolveForStartup().summary.ref.id)
            assertEquals(rejected.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, owner, prior + (ref to body))
            val revision = owner.status().catalogRevision
            assertEquals(ref to body, importLocally(owner, body))
            assertEquals(revision, owner.status().catalogRevision)
        }
    }

    @Test fun `backup restore retains identical bytes after rolled back managed cleanup retries`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val ref = owner.preview(body).summary!!.ref
            val backup = owner.exportBackup().let { it.copy(revisions = it.revisions + ProfileBackupRevision(ref, body)) }
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            var restarts = 0
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry()
            assertEquals(ref, owner.resolveForStartup().summary.ref)
            owner = registry()
            assertEquals("generic", owner.resolveForStartup().summary.ref.id)
            val rolledBack = owner.managedStatus().receipt!!
            assertEquals("rolled_back", rolledBack.state)
            assertEquals(body, file.readText())

            persistence.blocked = emptySet()
            fun restore(): ProfileBackupRestoreResult = owner.restoreBackup(backup, owner.planBackupRestore(backup).expectedCatalogRevision)
            val restored = restore()
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
            assertFalse(restored.restartRequired)
            assertEquals(rolledBack.toJson().toString(), apply().receipt!!.toJson().toString())
            assertEquals(1, restarts)

            owner = registry()
            assertEquals("generic", owner.resolveForStartup().summary.ref.id)
            assertEquals(rolledBack.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, owner, prior + (ref to body))
            val revision = owner.status().catalogRevision
            val repeated = restore()
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, repeated.outcome)
            assertEquals(prior.keys + ref, repeated.alreadyPresent.toSet())
            assertTrue(repeated.imported.isEmpty())
            assertEquals(revision, owner.status().catalogRevision)
        }
    }

    @Test fun `manual reimport rescues only the chosen revision from a healthy managed prune`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(revisions = 2, persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            val (keep, keepBody) = prior.entries.first()
            val discard = (prior.keys - keep).single()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val unrelated = importLocally(owner, ProfileYaml.serialize(testProfileDocument(id = "unrelated-profile")))
            var restarts = 0
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry()
            val startup = owner.resolveForStartup()
            persistence.blocked = prior.keys.map { importedFile(directory, it) }.toSet()
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            val applied = owner.managedStatus().receipt!!
            assertEquals("applied", applied.state)
            assertEquals(keepBody, importedFile(directory, keep).readText())
            assertTrue(importedFile(directory, discard).isFile)

            persistence.blocked = emptySet()
            assertEquals(keep to keepBody, importLocally(owner, keepBody))
            assertEquals(applied.toJson().toString(), apply().receipt!!.toJson().toString())
            assertEquals(1, restarts)

            owner = registry()
            assertEquals(startup.summary.ref, owner.resolveForStartup().summary.ref)
            assertEquals(applied.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, owner, mapOf(keep to keepBody, startup.summary.ref to body, unrelated))
            assertNull(owner.exportProfile(discard))
            assertFalse(importedFile(directory, discard).exists())
        }
    }

    @Test fun `local import acknowledged during managed activation survives a later rollback`() {
        withLegacyCatalog { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            var restarts = 0
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { restarts++; true })
            val pending = apply().receipt!!
            val ref = requireNotNull(pending.ref)
            assertEquals("pending", pending.state)
            val preview = owner.preview(body)
            val local = owner.importProfile(body, preview.previewToken!!)
            assertEquals(pending.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())

            owner = registry()
            assertEquals(ref, owner.resolveForStartup().summary.ref)
            owner = registry()
            assertEquals("generic", owner.resolveForStartup().summary.ref.id)
            val rolledBack = apply().receipt!!
            assertEquals("rolled_back", rolledBack.state)
            assertEquals(1, restarts)
            owner = registry()
            when (local) {
                is ProfileMutation.Success -> assertEquals(body, owner.exportProfile(ref))
                is ProfileMutation.Rejected -> assertEquals(ref to body, importLocally(owner, body))
            }
            assertLocalRevisions(directory, registry(), prior + (ref to body))
        }
    }

    @Test fun `pin-only restore keeps the exact local revision after a transient cleanup failure`() {
        assertExactPinOnlyRestore(emptyMap())
    }

    @Test fun `pin-only restore keeps the exact local revision when a bundled profile shares its ID`() {
        val bundled = testProfileDocument()
        assertExactPinOnlyRestore(mapOf("${bundled.id}.yaml" to ProfileYaml.serialize(bundled)))
    }

    private fun assertExactPinOnlyRestore(additionalBundled: Map<String, String>) {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(persistence = persistence, additionalBundled = additionalBundled) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val ref = owner.preview(body).summary!!.ref
            val pin = ProfileSelection.Pinned(ref)
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { false })
            val rolledBack = apply().receipt!!
            assertEquals("rolled_back", rolledBack.state)
            assertEquals("managed-import-busy", apply().error)
            assertEquals(body, file.readText())

            owner = registry()
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            persistence.blocked = emptySet()

            val restored = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
            assertTrue(restored.selectionStaged)
            assertTrue(restored.restartRequired)
            assertEquals(pin, restored.status.activation.desired)
            assertTrue(restored.imported.isEmpty())
            assertLocalRevisions(directory, owner, prior + (ref to body))

            owner = registry()
            val startup = owner.resolveForStartup()
            assertEquals(ref, startup.summary.ref)
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            assertEquals(rolledBack.toJson().toString(), apply().receipt!!.toJson().toString())

            owner = registry()
            assertEquals(ref, owner.resolveForStartup().summary.ref)
            assertEquals(pin, owner.status().selection)
            assertEquals(ref, owner.status().active!!.ref)
            assertLocalRevisions(directory, owner, prior + (ref to body))
        }
    }

    @Test fun `pin-only restore rescues one revision from healthy managed pruning and retires its sibling`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(revisions = 2, persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            val (keep, keepBody) = prior.entries.first()
            val discarded = (prior.keys - keep).single()
            val keepFile = importedFile(directory, keep)
            val discardedFile = importedFile(directory, discarded)
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            var restarts = 0
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry()
            val managed = owner.resolveForStartup()
            persistence.blocked = setOf(keepFile, discardedFile)
            assertTrue(owner.markActivationHealthy(managed.activationGeneration!!))
            assertEquals("applied", owner.managedStatus().receipt!!.state)
            assertLocalRevisions(directory, owner, prior + (managed.summary.ref to body))

            owner = registry()
            val pin = ProfileSelection.Pinned(keep)
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            persistence.blocked = setOf(keepFile)
            val keepUnlinks = persistence.attempted.count { it == keepFile }
            val restored = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
            assertEquals(pin, restored.status.activation.desired)
            assertEquals(keepUnlinks, persistence.attempted.count { it == keepFile })
            assertNull(owner.exportProfile(discarded))
            assertFalse(discardedFile.exists())

            owner = registry()
            val startup = owner.resolveForStartup()
            assertEquals(keep, startup.summary.ref)
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            persistence.blocked = emptySet()
            apply()
            assertEquals(1, restarts)
            owner = registry()
            assertEquals(keep, owner.resolveForStartup().summary.ref)
            assertLocalRevisions(directory, owner, mapOf(keep to keepBody, managed.summary.ref to body))
            assertNull(owner.exportProfile(discarded))
        }
    }

    @Test fun `blocked managed cleanup protects a backup pin and refuses an overlapping manual import`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val ref = owner.preview(body).summary!!.ref
            val unchanged = owner.status()
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            val rolledBack = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { false }).receipt!!
            assertEquals("rolled_back", rolledBack.state)
            assertEquals(body, file.readText())

            owner = registry()
            val unrelatedBody = ProfileYaml.serialize(testProfileDocument(id = "unrelated-profile"))
            val unrelated = owner.preview(unrelatedBody).summary!!.ref
            val pin = ProfileSelection.Pinned(ref)
            val backup = ProfileBackup(revisions = listOf(ProfileBackupRevision(unrelated, unrelatedBody)),
                selection = pin, active = unchanged.active?.ref, lastKnownGood = unchanged.lastKnownGood)
            fun attemptImport() = owner.importProfile(body, owner.preview(body).previewToken!!)
            fun restore() = owner.restoreBackup(backup, owner.planBackupRestore(backup).expectedCatalogRevision)
            assertTrue(attemptImport() is ProfileMutation.Rejected)
            val pinUnlinks = persistence.attempted.count { it == file }
            val restored = restore()
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
            assertTrue(restored.selectionStaged)
            assertEquals(pin, restored.status.activation.desired)
            assertEquals(pinUnlinks, persistence.attempted.count { it == file })
            assertEquals(rolledBack.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, registry(), prior + mapOf(ref to body, unrelated to unrelatedBody))
        }
    }

    @Test fun `pin-only restore leaves catalogue and selection unchanged when ownership cannot persist`() {
        val persistence = BlockedRevisionUnlinks()
        val preferences = FaultedPreferences()
        withLegacyCatalog(persistence = persistence, preferences = preferences) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val ref = owner.preview(body).summary!!.ref
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            val rolledBack = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { false }).receipt!!
            assertEquals("rolled_back", rolledBack.state)

            val unrelatedBody = ProfileYaml.serialize(testProfileDocument(id = "unrelated-profile"))
            val unrelated = owner.preview(unrelatedBody).summary!!.ref
            val pin = ProfileSelection.Pinned(ref)
            val backup = ProfileBackup(revisions = listOf(ProfileBackupRevision(unrelated, unrelatedBody)),
                selection = pin, active = null, lastKnownGood = null)
            owner = registry()
            val before = owner.status()
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            persistence.blocked = emptySet()
            var writeFailed = false
            preferences.canWrite = {
                val previousFailure = writeFailed
                writeFailed = true
                previousFailure
            }
            val refused = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertTrue(writeFailed)
            assertEquals(ProfileBackupRestoreOutcome.REJECTED, refused.outcome)
            assertFalse(refused.selectionStaged)
            assertTrue(refused.imported.isEmpty())
            assertEquals(before.selection, owner.status().selection)
            assertEquals(before.activation, owner.status().activation)
            assertNull(owner.exportProfile(unrelated))
            assertFalse(importedFile(directory, unrelated).exists())
            assertEquals(rolledBack.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, owner, prior + (ref to body))

            preferences.canWrite = { true }
            owner = registry()
            val restored = owner.restoreBackup(backup, owner.planBackupRestore(backup).expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, restored.outcome)
            assertEquals(pin, restored.status.activation.desired)
            assertLocalRevisions(directory, registry(), prior + mapOf(ref to body, unrelated to unrelatedBody))
        }
    }

    @Test fun `pin-only restore rejects malformed UTF-8 that decodes to the confirmed profile`() {
        val persistence = BlockedRevisionUnlinks()
        withLegacyCatalog(persistence = persistence) { directory, registry, prior ->
            val owner = registry()
            val prefix = ProfileYaml.serialize(testProfileDocument(version = "2.0.0")) + "\n# Restore marker "
            val body = "$prefix\uFFFD\n"
            val ref = owner.preview(body).summary!!.ref
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            val rolledBack = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { false }).receipt!!
            assertEquals("rolled_back", rolledBack.state)

            val pin = ProfileSelection.Pinned(ref)
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            val before = owner.status()
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            assertEquals(body, owner.exportProfile(ref))
            val malformed = prefix.toByteArray(Charsets.UTF_8) + byteArrayOf(0x80.toByte(), '\n'.code.toByte())
            assertEquals(body, malformed.toString(Charsets.UTF_8))
            file.writeBytes(malformed)
            persistence.blocked = emptySet()

            val refused = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.REJECTED, refused.outcome)
            assertFalse(refused.selectionStaged)
            assertEquals(before.selection, owner.status().selection)
            assertEquals(before.activation, owner.status().activation)
            assertArrayEquals(malformed, file.readBytes())
            assertEquals(rolledBack.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            assertLocalRevisions(directory, registry(), prior)
        }
    }

    @Test fun `pin-only restore cannot adopt a provisional revision above the per-ID quota`() {
        val persistence = BlockedRevisionUnlinks()
        val preferences = FaultedPreferences()
        withLegacyCatalog(ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID, persistence, preferences = preferences) { directory, registry, prior ->
            var owner = registry()
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val ref = owner.preview(body).summary!!.ref
            val file = importedFile(directory, ref)
            persistence.blocked = setOf(file)
            fun apply(restart: () -> Boolean) = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, restart)
            val rolledBack = apply {
                // Refuse a standalone catalogue reservation so the same registry still knows the
                // provisional revision before a reload gives its slot back to the original catalogue.
                preferences.canWrite = { values -> values.singleOrNull()?.second !is Long }
                false
            }.receipt!!
            assertEquals("rolled_back", rolledBack.state)
            assertEquals(body, owner.exportProfile(ref))
            assertEquals(body, file.readText())
            preferences.canWrite = { true }

            val pin = ProfileSelection.Pinned(ref)
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            val before = owner.status()
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            val refused = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.REJECTED, refused.outcome)
            assertFalse(refused.selectionStaged)
            assertEquals(before.selection, owner.status().selection)
            assertEquals(before.activation, owner.status().activation)
            assertEquals(body, file.readText())

            persistence.blocked = emptySet()
            assertEquals(rolledBack.toJson().toString(), apply { error("A rolled back intent cannot restart") }.receipt!!.toJson().toString())
            owner = registry()
            assertNull(owner.exportProfile(ref))
            assertFalse(file.exists())
            assertLocalRevisions(directory, owner, prior)
            assertEquals(prior.keys, owner.exportBackup().revisions.map { it.ref }.toSet())
        }
    }

    @Test fun `pin-only restore refuses hidden imported revision instead of substituting the bundled profile`() {
        val persistence = BlockedRevisionUnlinks()
        val bundled = testProfileDocument()
        val bundledBody = ProfileYaml.serialize(bundled)
        withLegacyCatalog(
            revisions = ProfileMetadata.MAX_IMPORTED_REVISIONS_PER_ID,
            persistence = persistence,
            additionalBundled = mapOf("${bundled.id}.yaml" to bundledBody),
        ) { directory, registry, prior ->
            var owner = registry()
            val incoming = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val exact = owner.preview(incoming).summary!!.ref
            val exactFile = importedFile(directory, exact)
            persistence.blocked = setOf(exactFile)
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1,
                incoming, null, { true }, { true }, { false })
            val rolledBack = apply().receipt!!
            assertEquals("rolled_back", rolledBack.state)

            val pin = ProfileSelection.Pinned(exact)
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            repeat(2) {
                owner = registry()
                assertEquals(incoming, exactFile.readText())
                assertNull(owner.exportProfile(exact))
                assertEquals(bundledBody, owner.exportProfile(ProfileRef(bundled.id, ProfileYaml.sha256(bundledBody))))
                val before = owner.status()
                val plan = owner.planBackupRestore(backup)
                if (plan.valid) assertEquals(pin, plan.selection)
                val refused = owner.restoreBackup(backup, plan.expectedCatalogRevision)
                assertEquals(ProfileBackupRestoreOutcome.REJECTED, refused.outcome)
                assertFalse(refused.selectionStaged)
                assertEquals(before.selection, owner.status().selection)
                assertEquals(before.activation, owner.status().activation)
                assertEquals(incoming, exactFile.readText())
                assertLocalRevisions(directory, owner, prior)
            }

            persistence.blocked = emptySet()
            assertEquals(rolledBack.toJson().toString(), apply().receipt!!.toJson().toString())
            assertFalse(exactFile.exists())
            assertLocalRevisions(directory, registry(), prior)
        }
    }

    @Test fun `restore reports partial when a sibling was pruned before ownership failed`() {
        assertPartialAfterCleanupMutation(failOwnershipWrite = true)
    }

    @Test fun `restore reports partial when a later sibling unlink fails`() {
        assertPartialAfterCleanupMutation(failOwnershipWrite = false)
    }

    private fun assertPartialAfterCleanupMutation(failOwnershipWrite: Boolean) {
        val persistence = BlockedRevisionUnlinks()
        val preferences = FaultedPreferences()
        val revisions = if (failOwnershipWrite) 2 else 3
        withLegacyCatalog(revisions, persistence, preferences = preferences) { directory, registry, prior ->
            var owner = registry()
            val (keep, keepBody) = prior.entries.first()
            val keepFile = importedFile(directory, keep)
            val siblings = (prior.keys - keep).associateWith { importedFile(directory, it) }
            val body = ProfileYaml.serialize(testProfileDocument(version = "2.0.0"))
            val pending = owner.managedApply("installation:panel", "a".repeat(64), 1,
                body, null, { true }, { true }, { true }).receipt!!
            assertEquals("pending", pending.state)
            owner = registry()
            val managed = owner.resolveForStartup()
            persistence.blocked = siblings.values.toSet() + keepFile
            assertTrue(owner.markActivationHealthy(managed.activationGeneration!!))
            val applied = owner.managedStatus().receipt!!
            assertEquals("applied", applied.state)
            assertLocalRevisions(directory, owner, prior + (managed.summary.ref to body))

            owner = registry()
            val pin = ProfileSelection.Pinned(keep)
            val backup = ProfileBackup(revisions = emptyList(), selection = pin, active = null, lastKnownGood = null)
            val before = owner.status()
            val plan = owner.planBackupRestore(backup)
            assertTrue(plan.valid)
            assertEquals(pin, plan.selection)
            persistence.blocked = setOf(keepFile)
            if (failOwnershipWrite) {
                preferences.canWrite = { values ->
                    values.size != 2 || values.none { (_, value) ->
                        value is String && ManagedProfileReceipt.parse(value)?.state == "applied"
                    }
                }
            } else {
                var allowNextUnlink = true
                persistence.allowDelete = { file ->
                    if (file in siblings.values) allowNextUnlink.also { allowNextUnlink = false } else true
                }
            }
            val partial = owner.restoreBackup(backup, plan.expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.PARTIAL, partial.outcome)
            assertEquals("backup-catalog-changed-selection-unchanged", partial.presentation?.code)
            assertTrue(partial.message.contains("Selection was unchanged."))
            assertFalse(partial.selectionStaged)
            assertFalse(partial.restartRequired)
            assertTrue(partial.imported.isEmpty())
            assertEquals(before.selection, owner.status().selection)
            assertEquals(before.activation, owner.status().activation)
            assertEquals(applied.toJson().toString(), owner.managedStatus().receipt!!.toJson().toString())
            val discarded = siblings.filterValues { !it.exists() }.keys.single()
            assertNull(owner.exportProfile(discarded))

            owner = registry()
            assertLocalRevisions(directory, owner, (prior - discarded) + (managed.summary.ref to body))
            assertEquals(before.selection, owner.status().selection)
            assertEquals(before.activation, owner.status().activation)
            persistence.allowDelete = { true }
            preferences.canWrite = { true }
            val retry = owner.restoreBackup(backup, owner.planBackupRestore(backup).expectedCatalogRevision)
            assertEquals(ProfileBackupRestoreOutcome.SUCCEEDED, retry.outcome)
            assertEquals(pin, retry.status.activation.desired)
            owner = registry()
            val startup = owner.resolveForStartup()
            assertEquals(keep, startup.summary.ref)
            assertTrue(owner.markActivationHealthy(startup.activationGeneration!!))
            assertLocalRevisions(directory, registry(), mapOf(keep to keepBody, managed.summary.ref to body))
            siblings.values.forEach { assertFalse(it.exists()) }
        }
    }

    private class BlockedRevisionUnlinks : ProfileRevisionPersistence by FileProfileRevisionPersistence {
        var blocked = emptySet<File>()
        var allowDelete: (File) -> Boolean = { true }
        val attempted = mutableListOf<File>()

        override fun delete(file: File): Boolean {
            attempted += file
            return file !in blocked && allowDelete(file) && FileProfileRevisionPersistence.delete(file)
        }
    }

    private class FaultedPreferences(
        private val delegate: ProfilePreferences = TransientProfilePreferences(),
    ) : ProfilePreferences by delegate {
        var canWrite: (List<Pair<String, Any?>>) -> Boolean = { true }

        override fun put(vararg values: Pair<String, Any?>): Boolean =
            canWrite(values.asList()) && delegate.put(*values)
    }

    private fun withLegacyCatalog(
        revisions: Int = 1,
        persistence: ProfileRevisionPersistence = FileProfileRevisionPersistence,
        additionalBundled: Map<String, String> = emptyMap(),
        preferences: ProfilePreferences = TransientProfilePreferences(),
        check: (File, () -> RuntimeProfileRegistry, Map<ProfileRef, String>) -> Unit,
    ) {
        val directory = scratchDirectory("managed-profile-legacy-catalog").toFile()
        try {
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true))) + additionalBundled
            fun registry() = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L }, persistence)
            val owner = registry()
            owner.resolveForStartup().also { assertTrue(owner.markStartupHealthy(it.summary.ref)) }
            val prior = (0 until revisions).associate { index ->
                importLocally(owner, ProfileYaml.serialize(testProfileDocument(version = "0.9.$index")))
            }
            assertLocalRevisions(directory, registry(), prior)
            check(directory, ::registry, prior)
        } finally { directory.deleteRecursively() }
    }

    private fun importLocally(owner: RuntimeProfileRegistry, raw: String): Pair<ProfileRef, String> {
        val preview = owner.preview(raw)
        assertTrue(owner.importProfile(raw, preview.previewToken!!) is ProfileMutation.Success)
        return preview.summary!!.ref to raw
    }

    private fun assertLocalRevisions(directory: File, reloaded: RuntimeProfileRegistry, revisions: Map<ProfileRef, String>) {
        revisions.forEach { (ref, raw) ->
            val file = importedFile(directory, ref)
            assertTrue("Missing manual revision $ref", file.isFile)
            assertArrayEquals(raw.toByteArray(Charsets.UTF_8), file.readBytes())
            assertEquals(raw, reloaded.exportProfile(ref))
        }
    }

    private fun importedFile(directory: File, ref: ProfileRef): File =
        File(directory, "device-profiles/imported/${ref.id}/${ref.revision}.yaml")

    @Test fun `admission failures preserve monotonic receipt and rejected bytes cannot replay different content`() {
        val directory = scratchDirectory("managed-profile-admission").toFile()
        try {
            val preferences = TransientProfilePreferences()
            val bundled = mapOf("generic.yaml" to ProfileYaml.serialize(testProfileDocument(id = "generic", fallback = true)))
            val owner = RuntimeProfileRegistry(directory, preferences, { bundled }, facts, "1.1.0", { 0L })
            owner.resolveForStartup().also { owner.markStartupHealthy(it.summary.ref) }
            val body = ProfileYaml.serialize(testProfileDocument())
            var restarts = 0
            fun apply(sequence: Long, raw: String = body, expected: Long? = null, restartAllowed: () -> Boolean = { true }, restart: () -> Boolean = { restarts++; true }) =
                owner.managedApply("installation:panel", "a".repeat(64), sequence, raw, expected, { true }, restartAllowed, restart)
            assertEquals("catalog-stale", apply(1, expected = -1).error)
            assertNull(owner.managedStatus().receipt)
            assertEquals("destructive-operation-in-progress", apply(1, restartAllowed = { false }).error)
            assertNull(owner.managedStatus().receipt)
            assertEquals("rejected", apply(1, raw = "not valid profile").receipt!!.state)
            assertEquals("stale-intent", apply(1).error)
            assertEquals("rejected", apply(1, raw = "not valid profile").receipt!!.state)
            assertEquals(0, restarts)
            assertEquals("pending", apply(2).receipt!!.state)
            assertEquals("activation-in-progress", apply(3).error)
            assertEquals(2L, owner.managedStatus().receipt!!.sequence)
            assertEquals(1, restarts)
            assertTrue(owner.abortPendingActivation("test restart refusal"))
            assertEquals("rolled_back", owner.managedStatus().receipt!!.state)
            assertEquals("rolled_back", apply(3, restart = { false }).receipt!!.state)
            assertEquals(3L, owner.managedStatus().receipt!!.sequence)
            assertEquals(1, restarts)
        } finally { directory.deleteRecursively() }
    }

    @Test fun `native comparison ignores revision descriptions and map ordering but retains every operational section and trust`() {
        val directory = scratchDirectory("managed-profile-equivalence").toFile()
        try {
            val owner = RuntimeProfileRegistry(directory, TransientProfilePreferences(), { emptyMap() }, facts, "1.1.0", { 0L })
            val document = testProfileDocument()
            fun fingerprint(candidate: ProfileDocument): ProfileEffectiveConfiguration =
                owner.preview(ProfileYaml.serialize(candidate)).summary!!.effectiveConfiguration!!
            val original = fingerprint(document)
            assertEquals(original, fingerprint(document.copy(id = "other.name", displayName = "Other name", version = "2.0.0", metadata = document.metadata.copy(author = "Other author"))))
            assertEquals(1, original.version)
            assertNotEquals(original, fingerprint(document.copy(hardware = document.hardware.copy(hasSpeaker = false))))
            assertNotEquals(original, fingerprint(document.copy(platform = document.platform.copy(hasRecents = false))))
            assertNotEquals(original, fingerprint(document.copy(sensors = document.sensors.copy(roomTempOffsetC = 1f))))
            assertNotEquals(original, fingerprint(document.copy(input = document.input.copy(hasPhysicalButtons = false))))
            assertNotEquals(original, fingerprint(document.copy(match = document.match.copy(priority = 501))))
            assertNotEquals(original, fingerprint(document.copy(settingDefaults = mapOf("friendly_name" to "another"))))
            assertNotEquals(original, fingerprint(document.copy(id = "meta-portal-10-gen2")))
            assertNotEquals(original, ProfileEffectiveConfiguration.of(document, ProfileOrigin.BUNDLED))
        } finally { directory.deleteRecursively() }
    }
}
