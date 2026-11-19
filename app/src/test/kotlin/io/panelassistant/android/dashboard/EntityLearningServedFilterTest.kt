package io.panelassistant.android.dashboard

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.servedEntityFilterState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class EntityLearningServedFilterTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun actualManagerHandsOverEqualIdsWithoutRendererNotificationOrScanAdmission() = runTest {
        val preferences = preparedPreferences()
        val config = Config(preferences.instance)
        val directory = temporary.newFolder()
        var changes = 0
        val manager = EntityLearningManager(context(directory), config, backgroundScope, onFilterChanged = { changes++ })
        try {
            val result = manager.applyServedFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS))
            assertEquals(ServedEntityFilterStatus.APPLIED, result.status)
            assertFalse(result.streamChanged)
            assertEquals(0, changes)
            manager.start()
            assertFalse(manager.syncNow())
            assertFalse(manager.probeDashboardChange("test"))
            assertFalse(manager.setEnabled(false))
            assertTrue(runCatching { manager.activate(true) }.isFailure)
            assertTrue(runCatching { manager.setPromotionPolicy(false, false) }.isFailure)
            assertTrue(runCatching { manager.resetEvidence(true, true) }.isFailure)
            assertTrue(runCatching { manager.ignoreAllBlockingIssues() }.isFailure)
            assertEquals(IDS, config.dashboardEntityFilterIds)
            assertTrue("The served paths must not open a derived catalogue", directory.listFiles().orEmpty().none { it.name == EntityCatalogStore.DATABASE_NAME })
            val addition = IDS + "sensor.new"
            assertTrue(manager.applyServedFilter(INSTANCE, addition, EntityFilterProtocol.hash(addition)).streamChanged)
            assertEquals(1, changes)
            assertFalse(manager.applyServedFilter(INSTANCE, addition, EntityFilterProtocol.hash(addition)).changed)
            assertEquals(1, changes)
        } finally {
            manager.close()
        }
    }

    @Test fun failedActualManagerApplyDoesNotNotifyOrPublishAuthority() = runTest {
        val preferences = preparedPreferences()
        val config = Config(preferences.instance)
        val before = config.dashboardEntityBackupState()
        var changes = 0
        val manager = EntityLearningManager(context(temporary.newFolder()), config, backgroundScope, onFilterChanged = { changes++ })
        try {
            preferences.commitsSucceed.set(false)
            val addition = IDS + "sensor.new"
            val result = manager.applyServedFilter(INSTANCE, addition, EntityFilterProtocol.hash(addition))
            assertEquals(ServedEntityFilterStatus.PERSIST_FAILED, result.status)
            assertEquals(before, config.dashboardEntityBackupState())
            assertEquals(null, config.servedEntityFilterState())
            assertEquals(0, changes)
        } finally {
            manager.close()
        }
    }

    private fun preparedPreferences() = fakePreferences(initial = mapOf(
        "panel_id" to "served-manager", "friendly_name" to "Served manager",
        "ha_url" to ORIGIN, "home_dashboard" to "/office-panel", "dashboard_entity_learning" to true,
    )).also { preferences ->
        val config = Config(preferences.instance)
        assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
        assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
    }

    private fun context(directory: File) = object : ContextWrapper(null) {
        override fun getFilesDir(): File = directory
        override fun getNoBackupFilesDir(): File = directory
        override fun getDatabasePath(name: String): File = File(directory, name)
        override fun getApplicationContext() = this
    }

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val INSTANCE = "ha-served-manager"
        val IDS = listOf("light.office", "sensor.office")
    }
}
