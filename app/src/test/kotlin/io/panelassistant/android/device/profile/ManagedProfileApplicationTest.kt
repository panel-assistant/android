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
            fun apply() = owner.managedApply("installation:panel", "a".repeat(64), 1, body, null, { true }, { true }, { restarts++; true })
            assertEquals("pending", apply().receipt!!.state)
            owner = registry(); owner.resolveForStartup()
            owner = registry(); val fallback = owner.resolveForStartup()
            assertEquals("generic", fallback.summary.ref.id)
            assertEquals("rolled_back", owner.managedStatus().receipt!!.state)
            assertFalse(apply().ok)
            assertEquals(1, restarts)
            assertEquals("generic", owner.status().active!!.ref.id)
        } finally { directory.deleteRecursively() }
    }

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
