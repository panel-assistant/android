package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.entityLearningHold
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterPrototype
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CentralOnlyEntityRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun legacySelectionIsPreservedForMigrationAndCannotMasqueradeAsServed() {
        val target = dashboardEntityTargetKey(INSTANCE, PATH)
        val preferences = fakePreferences(seed + mapOf(
            "dashboard_entity_instance" to INSTANCE, "dashboard_entity_instance_origin" to ORIGIN,
            "dashboard_entity_dashboard_path" to PATH, "dashboard_entity_filter_instance" to target,
            "dashboard_entity_filter_enabled" to true, "dashboard_entity_filter_ids" to OLD,
            "dashboard_entity_learning_applied" to true, "dashboard_entity_applied_instance" to target,
            "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        val before = preferences.values.toMap()
        assertNull(config.servedEntityFilterState())
        assertEquals(listOf(OLD), config.rawDashboardEntityFilterIds)
        assertEquals(if (centralOnly) emptyList() else listOf(OLD), config.dashboardEntityFilterIds)
        assertEquals(!centralOnly, config.dashboardEntityFilterEnabled)
        assertFalse(config.canAcceptFirstServedEntityFilter(target))
        val result = config.commitServedEntityFilter(INSTANCE, IDS, HASH, expectedOrigin = ORIGIN)
        if (centralOnly) {
            assertEquals(ServedEntityFilterStatus.NOT_COMMANDABLE, result.status)
            assertFalse(config.commitDashboardEntitySubscription(true, IDS, true))
            assertFalse(config.commitDashboardManualEntityFilter(true, IDS))
            assertFalse(config.setDashboardEntityOverrides(mapOf("sensor.other" to "pinned")))
            assertEquals(before, preferences.values)
        } else {
            assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
        }
    }

    @Test fun confirmedFirstSetSurvivesProcessLossButNeverCrossesInstancesOrReactivatesAfterRelease() {
        val prefs = fakePreferences(seed + ("dashboard_entity_learning" to true))
        val config = Config(prefs.instance)
        config.prepareDashboardEntityInstance(ORIGIN, PATH, INSTANCE)
        assertFalse(config.dashboardEntityFilterEnabled)
        assertEquals(!centralOnly, entityLearningHold(config))
        assertTrue(io.panelassistant.android.dashboard.shouldHoldRendererForEntityBootstrap(config))
        val target = config.dashboardEntityTargetKey
        assertTrue(config.canAcceptFirstServedEntityFilter(target))
        assertEquals(ServedEntityFilterStatus.APPLIED,
            config.commitServedEntityFilter(INSTANCE, IDS, HASH, expectedOrigin = ORIGIN, expectedFirstTarget = target).status)
        val reopened = Config(prefs.instance)
        assertTrue(reopened.dashboardEntityFilterEnabled)
        assertEquals(IDS, reopened.servedEntityFilterState()!!.embodiedIds)
        val other = Config(fakePreferences(prefs.values + ("ha_url" to "https://different.test")).instance)
        assertFalse(other.dashboardEntityFilterEnabled)
        assertTrue(other.dashboardEntityFilterIds.isEmpty())
        assertNull(other.servedEntityFilterState())
        assertEquals(ServedEntityFilterStatus.STALE_INSTANCE, other.releaseServedEntityFilter(INSTANCE, ORIGIN).status)
        val release = reopened.releaseServedEntityFilter(INSTANCE, ORIGIN)
        assertEquals(ServedEntityFilterStatus.APPLIED, release.status)
        assertEquals(centralOnly, release.streamChanged)
        assertNull(reopened.servedEntityFilterState())
        assertEquals(!centralOnly, reopened.dashboardEntityFilterEnabled)
        assertEquals(if (centralOnly) emptyList() else IDS, reopened.dashboardEntityFilterIds)
    }

    @Test fun freshAssessmentDoesNotStartLocalScanningOrOverrideAnExplicitOptOut() = runTest {
        val prefs = fakePreferences(seed)
        val config = Config(prefs.instance)
        assertEquals(centralOnly, config.dashboardEntityLearningEnabled)
        assertFalse(Config(fakePreferences(seed + ("dashboard_entity_learning" to false)).instance).dashboardEntityLearningEnabled)
        if (centralOnly) {
            assertNotNull(PanelAssistantEntityFilterPrototype.runtimeFactory())
            assertNotNull(PanelAssistantEntityFilterPrototype.captureDependencies())
            val directory = temporary.newFolder()
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = directory
                override fun getNoBackupFilesDir(): File = directory
                override fun getDatabasePath(name: String): File = File(directory, name)
                override fun getApplicationContext() = this
            }
            val manager = EntityLearningManager(context, config, backgroundScope, onFilterChanged = { fail("local selection changed") })
            try {
                manager.start()
                assertEquals("", config.dashboardEntityInstanceKey)
                assertFalse(manager.syncNow())
                assertFalse(manager.probeDashboardChange("user-request"))
                assertFalse(manager.setEnabled(true))
                assertTrue(runCatching { manager.setOverride("sensor.extra", "pinned", false) }
                    .exceptionOrNull() is IllegalStateException)
                assertTrue(config.dashboardEntityOverrides.isEmpty())
                assertTrue(runCatching { manager.activate(true) }.isFailure)
                manager.onTargetConfigurationChanged()
                assertEquals("", config.dashboardEntityInstanceKey)
                assertFalse(manager.syncRunning())
                assertFalse(config.dashboardEntityFilterEnabled)
                assertEquals(emptyList<String>(), directory.list()?.toList())
            } finally {
                manager.close()
            }
        }
    }


    private companion object {
        val centralOnly get() = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY
        const val INSTANCE = "retained-instance"
        const val ORIGIN = "https://ha.example"
        const val PATH = "/kitchen-panel"
        const val OLD = "sensor.old"
        val IDS = listOf("sensor.server")
        val HASH = EntityFilterProtocol.hash(IDS)
        val seed = mapOf("panel_id" to "kitchen", "friendly_name" to "Kitchen", "ha_url" to ORIGIN, "home_dashboard" to PATH)
    }
}
