package io.panelassistant.android.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.Config
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.DashboardEntityDefaultResolverMigration
import io.panelassistant.android.clearDashboardEntityDefaultResolverRebootstrapPending
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.migrateDashboardEntityDefaultResolver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: on a local Auto dashboard whose scope a live read has verified, an owner's edit of the selection
 * (a pin, a confirmed exclusion, the promotion policy) leaves the renderer admitted, so the relaunch the changed
 * list causes installs the new list instead of the learning screen. A change of target (endpoint, credentials,
 * the dashboard setting) still re-opens the scope and holds.
 *
 * The real manager and catalogue over this device's SQLite, through the entry points the Entities routes call;
 * admission is the decision DashboardEntityGate applies at document start.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class AutoScopeAcrossEntityEditsTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val context = HistoricalCatalogFixture.isolatedContext(app, "auto-scope-edits")
    private val prefs = app.getSharedPreferences("auto-scope-edits-test", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before fun clean() {
        HistoricalCatalogFixture.clean(context)
        prefs.edit().clear().commit()
        AutoScopeVerification.invalidate()
    }

    @After fun tearDown() {
        scope.cancel()
        AutoScopeVerification.invalidate()
        HistoricalCatalogFixture.clean(context)
        prefs.edit().clear().commit()
    }

    /** A learned, applied Auto filter, as an updated panel holds one. */
    private fun settledAuto(): Config {
        prefs.edit()
            .putString("ha_url", "http://ha.local:8123")
            .putString("home_dashboard", "")
            .putString("dashboard_entity_instance", "url-key")
            .putString("dashboard_entity_instance_origin", "http://ha.local:8123")
            .putString("dashboard_entity_dashboard_path", "/")
            .putBoolean("dashboard_entity_learning", true)
            .commit()
        return Config(prefs).apply {
            assertEquals(DashboardEntityDefaultResolverMigration.REBOOTSTRAP, migrateDashboardEntityDefaultResolver())
            assertTrue(commitDashboardEntitySubscription(true, listOf("light.office"), applied = true))
            assertTrue(clearDashboardEntityDefaultResolverRebootstrapPending())
            assertTrue("fixture precondition", dashboardEntityFilterEnabled)
        }
    }

    @Test fun anOwnersSelectionEditKeepsTheVerifiedDashboardAdmitted() {
        val edits: List<Pair<String, (EntityLearningManager) -> Unit>> = listOf(
            "pin" to { m -> m.setOverride("sensor.extra", "pinned", force = false) },
            "confirmed exclusion" to { m -> m.setOverride("light.office", "forced_exclude", force = true) },
            "promotion policy" to { m -> m.setPromotionPolicy(staticRefs = true, runtimeRefs = false) },
        )
        for ((name, edit) in edits) {
            clean()
            val config = settledAuto()
            var relaunches = 0
            val manager = EntityLearningManager(context, config, scope, onFilterChanged = { relaunches++ })
            try {
                AutoScopeVerification.markVerified(config.homeDashboard)
                assertFalse("$name: control, admitted before the edit", shouldHoldRendererForEntityBootstrap(config))
                val before = config.dashboardEntityFilterIds
                edit(manager)
                assertTrue("$name: the edit changed the list and relaunched the renderer", relaunches > 0 && config.dashboardEntityFilterIds != before)
                assertFalse("$name: still admitted after the edit (relaunches=$relaunches)", shouldHoldRendererForEntityBootstrap(config))
            } finally {
                manager.close()
            }
        }
    }

    @Test fun aChangedTargetStillHoldsUntilAFreshRead() {
        val config = settledAuto()
        val manager = EntityLearningManager(context, config, scope, onFilterChanged = {})
        try {
            AutoScopeVerification.markVerified(config.homeDashboard)
            assertFalse(shouldHoldRendererForEntityBootstrap(config))
            manager.onTargetConfigurationChanged()
            assertTrue("a new target re-opens the scope", shouldHoldRendererForEntityBootstrap(config))
        } finally {
            manager.close()
        }
    }
}
