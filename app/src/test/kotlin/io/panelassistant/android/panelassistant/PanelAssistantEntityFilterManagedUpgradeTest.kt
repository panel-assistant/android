package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityLearningApplied
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.dashboardEntityOverrides
import io.panelassistant.android.dashboardEntityServerManaged
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.setDashboardEntityOverrides
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PanelAssistantEntityFilterManagedUpgradeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun packagedRuntimeKeepsLegacySelectionAndIntentUntilAGrantedApply() = runTest {
        val legacyPolicy = mapOf(
            "dashboard_entity_learning" to true,
            "dashboard_entity_auto_static" to false,
            "dashboard_entity_auto_runtime" to true,
        )
        val preferences = fakePreferences(legacyPolicy + mapOf(
            "panel_id" to "managed-upgrade",
            "friendly_name" to "Managed upgrade",
            "ha_url" to ORIGIN,
            "home_dashboard" to DASHBOARD,
        ))
        val legacyConfig = Config(preferences.instance)
        assertEquals(INSTANCE, legacyConfig.prepareDashboardEntityInstance(ORIGIN, DASHBOARD, INSTANCE))
        assertTrue(legacyConfig.adoptDashboardEntityInstance(ORIGIN, DASHBOARD, UUID, INSTANCE, INSTANCE))
        assertTrue(legacyConfig.commitDashboardEntitySubscription(true, IDS, applied = true))
        assertTrue(legacyConfig.setDashboardEntityOverrides(OVERRIDES))
        val legacyPreferences = preferences.values.toMap()

        val config = Config(preferences.instance)
        val directory = temporary.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun getApplicationContext() = this
        }
        var rendererChanges = 0
        val manager = EntityLearningManager(context, config, backgroundScope, onFilterChanged = { rendererChanges++ })
        val blobs = PanelAssistantBlobs(HaApiSessionProvider { error("Inline handover needs no blob transport") })
        val clock = { testScheduler.currentTime }
        try {
            val factory = PanelAssistantEntityFilterPrototype.runtimeFactory()
            if (!BuildConfig.ENTITY_FILTER_PROTOTYPE) {
                assertNull(factory)
                assertNotNull(PanelAssistantEntityFilterPrototype.recoveryFactory())
                assertLocalBaseline(config)
                assertEquals(legacyPreferences, preferences.values)
                return@runTest
            }

            val runtime = requireNotNull(factory).invoke(config, manager, clock, blobs)
            val hash = EntityFilterProtocol.hash(IDS)
            val lease = EntityFilterTelemetry.started(IDS, hash)
            try {
                val management = PanelAssistantManagement.of(
                    read = { error("Unexpected snapshot") },
                    write = { _, _ -> error("Unexpected generic settings write") },
                    entityFilters = runtime.management,
                    serve = { _, _, _ -> error("Typed apply fell through") },
                )

                fun applyRequest(grants: List<String>): JSONObject {
                    val session = PanelAssistantSession(
                        5, "upgrade-session", grants, "1",
                        connection = HaConnectionAdvertisement(UUID, "b".repeat(32), listOf(ORIGIN)),
                    )
                    val requests = PanelAssistantManagementRequests(backgroundScope, management, session, clock)
                    try {
                        assertLocalBaseline(config)
                        assertEquals(legacyPreferences, preferences.values)
                        requests.onRequest(PanelAssistantSessionEvent.Manage(
                            "upgrade-apply", session.token, PanelAssistantEntityFilterManagement.APPLY, null, 10_000L,
                            JSONObject().put("entity_ids", JSONArray(IDS)).put("hash", hash),
                        ))
                        runCurrent()
                        val answer = JSONObject(requireNotNull(requests.next(1L)))
                        requests.onSent(1L)
                        return answer
                    } finally {
                        requests.close()
                    }
                }

                assertEquals(EntityFilterAppliedAuthority("panel", hash), runtime.appliedAuthority(lease))
                val refused = applyRequest(listOf("management"))
                assertEquals("refused", refused.getString("outcome"))
                assertEquals("not_commandable", refused.getString("code"))

                val applied = applyRequest(listOf("management", "entity_filter"))
                assertEquals("applied", applied.getString("outcome"))
                assertFalse(applied.getJSONObject("result").getBoolean("pending"))
                assertEquals(EntityFilterAppliedAuthority("server", hash), runtime.appliedAuthority(lease))
                assertEquals(0, rendererChanges)

                val confirmed = preferences.values.toMap()
                assertFalse(manager.setEnabled(false))
                assertFalse(config.commitDashboardEntitySubscription(true, listOf("light.stale"), applied = true))
                assertFalse(config.setDashboardEntityOverrides(emptyMap()))
                assertEquals(confirmed, preferences.values)

                val reconnection = requireNotNull(runtime.recovery.capture(ORIGIN) { true })
                assertNull(runtime.recovery.accepted(reconnection, listOf("management")))
                assertEquals(confirmed, preferences.values)

                val offline = Config(fakePreferences(confirmed).instance)
                assertTrue(offline.dashboardEntityServerManaged)
                assertTrue(offline.dashboardEntityFilterEnabled)
                assertEquals(IDS, offline.dashboardEntityFilterIds)
                val served = requireNotNull(offline.servedEntityFilterState())
                assertEquals(IDS, served.wantedIds)
                assertEquals(IDS, served.embodiedIds)
                assertEquals(OVERRIDES, offline.dashboardEntityOverrides)
                assertEquals(legacyPolicy, confirmed.filterKeys { it in legacyPolicy })
            } finally {
                EntityFilterTelemetry.stop(lease)
                runtime.loads.close()
            }
        } finally {
            manager.close()
        }
    }

    private fun assertLocalBaseline(config: Config) {
        assertTrue(config.dashboardEntityFilterEnabled)
        assertTrue(config.dashboardEntityLearningEnabled)
        assertTrue(config.dashboardEntityLearningApplied)
        assertEquals(IDS, config.dashboardEntityFilterIds)
        assertEquals(OVERRIDES, config.dashboardEntityOverrides)
        assertFalse(config.dashboardEntityServerManaged)
        assertNull(config.servedEntityFilterState())
    }

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val DASHBOARD = "/office-panel"
        const val UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        val INSTANCE = EntityLearningProtocol.hash("ha-instance:$UUID")
        val IDS = listOf("light.office", "sensor.office")
        val OVERRIDES = mapOf("light.office" to "pinned", "sensor.unused" to "forced_exclude")
    }
}
