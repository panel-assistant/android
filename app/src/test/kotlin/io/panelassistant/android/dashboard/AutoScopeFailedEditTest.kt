package io.panelassistant.android.dashboard

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.clearDashboardEntityDefaultResolverRebootstrapPending
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.migrateDashboardEntityDefaultResolver
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoScopeFailedEditTest {
    @Test fun aFailedPinLeavesTheVerifiedDashboardAdmitted() {
        val directory = scratchDirectory("auto-scope").toFile()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = directory
            override fun getNoBackupFilesDir(): File = directory
            override fun getDatabasePath(name: String): File = File(directory, name)
            override fun getApplicationContext() = this
        }
        val prefs = fakePreferences(mapOf(
            "ha_url" to "http://ha.local:8123",
            "home_dashboard" to "",
            "dashboard_entity_instance" to "url-key",
            "dashboard_entity_instance_origin" to "http://ha.local:8123",
            "dashboard_entity_dashboard_path" to "/",
            "dashboard_entity_learning" to true,
        ))
        val config = Config(prefs.instance)
        config.migrateDashboardEntityDefaultResolver()
        assertTrue(config.commitDashboardEntitySubscription(true, listOf("light.office"), applied = true))
        assertTrue(config.clearDashboardEntityDefaultResolverRebootstrapPending())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val manager = EntityLearningManager(context, config, scope, onFilterChanged = { error("edit failed") })
        try {
            // Skip startup's Android database scan. This edit fails on the preference write before any SQL.
            EntityLearningManager::class.java.getDeclaredField("initialized").apply { isAccessible = true }.setBoolean(manager, true)
            AutoScopeVerification.invalidate()
            assertTrue(entityLearningHold(config))
            AutoScopeVerification.markVerified(config.homeDashboard)
            assertFalse(entityLearningHold(config))
            prefs.commitsSucceed.set(false)
            val failure = runCatching { manager.setOverride("sensor.extra", "pinned", force = false) }.exceptionOrNull()
            assertEquals("override preference commit failed", failure?.message)
            assertFalse("the original verified list is still usable", entityLearningHold(config))
        } finally {
            manager.close()
            scope.cancel()
            AutoScopeVerification.invalidate()
            directory.deleteRecursively()
        }
    }
}
