package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityOverrides
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.setDashboardEntityOverrides
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PanelAssistantFirstServedFilterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aWellFormedFirstApplyWithoutLocalEvidenceIsRefusedWithoutOpeningTheCatalog() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.preferences.values.toMap()
            fixture.request("without-evidence", firstSet())
            runCurrent()

            fixture.assertRefused("without-evidence", "not_commandable")
            assertEquals(before, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            assertFalse(File(fixture.directory, EntityCatalogStore.DATABASE_NAME).exists())
            assertEquals(0, fixture.rendererChanges)
        }
    }

    @Test fun aFirstApplyCannotTakeOverAfterLocalPromotionButOrdinaryHandoverCan() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val overrides = mapOf("light.office" to "pinned", "sensor.excluded" to "forced_exclude")
            fixture.request("late-first", firstSet())
            assertTrue(fixture.config.setDashboardEntityOverrides(overrides))
            assertTrue(fixture.config.commitDashboardEntitySubscription(true, IDS, applied = true))
            val promoted = fixture.preferences.values.toMap()
            runCurrent()

            fixture.assertRefused("late-first", "not_commandable")
            assertEquals(promoted, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            assertEquals(0, fixture.rendererChanges)

            fixture.request("ordinary", args())
            runCurrent()

            assertEquals("applied", fixture.answer("ordinary").getString("outcome"))
            assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
            assertEquals(IDS, fixture.config.servedEntityFilterState()?.embodiedIds)
            assertEquals(overrides, fixture.config.dashboardEntityOverrides)
            assertEquals(0, fixture.rendererChanges)
        }
    }

    @Test fun aFirstApplyFromAnotherInstanceOrPreviousDashboardPreservesTheCurrentTarget() = runTest {
        Fixture(backgroundScope).use { fixture ->
            fixture.request("old-dashboard", firstSet())
            fixture.config.setHomeDashboard("/new-panel/current-view")
            val moved = fixture.preferences.values.toMap()
            runCurrent()
            fixture.assertRefused("old-dashboard", "not_commandable")
            assertEquals(moved, fixture.preferences.values)

            fixture.request("other-instance", firstSet("/new-panel", "a".repeat(16)))
            runCurrent()
            fixture.assertRefused("other-instance", "not_commandable")
            assertEquals(moved, fixture.preferences.values)
            assertEquals(0, fixture.rendererChanges)
        }
    }

    @Test fun malformedFirstTargetsAreRefusedBeforeTheInlineOrBlobBodyCanApply() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.preferences.values.toMap()
            val invalidTargets = listOf(
                JSONObject.NULL,
                JSONArray(),
                target().apply { remove("custody_hash") },
                target().put("extra", true),
                target().put("instance", 17),
                target().put("path", "office-panel"),
                target().put("path", "/office-panel/view"),
                target().put("custody_hash", "a".repeat(63)),
                target().put("custody_hash", "A".repeat(64)),
            )
            val bodies = listOf(args(), JSONObject().put("hash", EntityFilterProtocol.hash(IDS))
                .put("blob", JSONObject().put("url", PanelAssistantBlobs.PATH + "abcdefghijklmnop")
                    .put("size", 1).put("sha256", "1".repeat(64))))
            for ((carrier, body) in bodies.withIndex()) {
                for ((index, invalid) in invalidTargets.withIndex()) {
                    val command = "malformed-$carrier-$index"
                    fixture.request(command, JSONObject(body.toString()).put("first_set_target", invalid))
                    runCurrent()
                    fixture.assertRefused(command, "invalid_value")
                    assertEquals(before, fixture.preferences.values)
                }
            }
        }
    }

    private inner class Fixture(scope: CoroutineScope) : AutoCloseable {
        val preferences = fakePreferences(initial = mapOf(
            "panel_id" to "first-served",
            "ha_url" to ORIGIN,
            "home_dashboard" to "/office-panel/view",
            "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        val directory = temporary.newFolder()
        var rendererChanges = 0
            private set
        private val manager: EntityLearningManager
        private val requests: PanelAssistantManagementRequests

        init {
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
            assertTrue(config.adoptDashboardEntityInstance(ORIGIN, "/office-panel", UUID, INSTANCE, INSTANCE))
            val context = object : ContextWrapper(null) {
                override fun getFilesDir() = directory
                override fun getNoBackupFilesDir() = directory
                override fun getDatabasePath(name: String) = File(directory, name)
                override fun getApplicationContext() = this
            }
            manager = EntityLearningManager(context, config, scope, onFilterChanged = { rendererChanges++ })
            val management = PanelAssistantManagement.of(
                read = { error("entity-filter apply must not read a status snapshot") },
                write = { _, _ -> error("entity-filter apply must not write generic settings") },
                entityFilters = PanelAssistantEntityFilterManagement(config, manager),
            )
            val connection = HaConnectionAdvertisement(UUID, "b".repeat(32), listOf(ORIGIN))
            val session = PanelAssistantSession(5, SESSION, listOf("management", "entity_filter"), "1", connection = connection)
            requests = PanelAssistantManagementRequests(scope, management, session, { 0L })
        }

        fun request(command: String, args: JSONObject) = requests.onRequest(PanelAssistantSessionEvent.Manage(
            command, SESSION, "entity_filter.apply", null, 1_000L, args,
        ))

        fun answer(command: String): JSONObject = JSONObject(requireNotNull(requests.next(1))).also {
            assertEquals(command, it.getString("command_id"))
        }

        fun assertRefused(command: String, code: String) {
            val reply = answer(command)
            assertEquals("refused", reply.getString("outcome"))
            assertEquals(code, reply.getString("code"))
        }

        override fun close() {
            requests.close()
            manager.close()
        }
    }

    private fun args() = JSONObject().put("hash", EntityFilterProtocol.hash(IDS)).put("entity_ids", JSONArray(IDS))

    private fun target(path: String = "/office-panel", instance: String = INSTANCE) = JSONObject()
        .put("instance", instance).put("path", path).put("custody_hash", "c".repeat(64))

    private fun firstSet(path: String = "/office-panel", instance: String = INSTANCE) =
        args().put("first_set_target", target(path, instance))

    private companion object {
        const val SESSION = "first-served-session"
        const val ORIGIN = "http://ha.test"
        const val UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val INSTANCE = EntityLearningProtocol.hash("ha-instance:$UUID")
        val IDS = listOf("light.office", "sensor.office")
    }
}
