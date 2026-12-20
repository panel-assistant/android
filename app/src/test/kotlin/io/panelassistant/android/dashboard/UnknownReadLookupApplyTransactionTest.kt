package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.setDashboardEntityFilter
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.concurrent.thread

/**
 * A card-read lookup's final apply checks its authority inside the same Config transaction as the
 * subscription write, so the owner's filter Off can never land between the check and the write.
 */
class UnknownReadLookupApplyTransactionTest {
    private fun config() = Config(fakePreferences(mapOf(
        "ha_url" to ORIGIN,
        "home_dashboard" to PATH,
        "dashboard_entity_filter_enabled" to true,
        "dashboard_entity_filter_ids" to "light.control",
        "dashboard_entity_learning" to true,
        "dashboard_entity_learning_applied" to true,
        "dashboard_entity_auto_runtime" to true,
        "dashboard_entity_auto_static" to true,
    ), true, null).instance).also { it.prepareDashboardEntityInstance(ORIGIN, PATH, "instance-key") }

    private fun Config.lookupApply() = commitDashboardEntitySubscription(
        true, listOf("light.control", "calendar.fresh"), applied = true,
        onlyIf = { unknownEntityReadLookupAllowed(this) },
    )

    @Test fun aLookupStillAllowedAppliesItsSubscription() {
        val config = config()
        assertTrue(config.lookupApply())
        assertTrue(config.dashboardEntityFilterEnabled)
        assertTrue("calendar.fresh" in config.dashboardEntityFilterIds)
    }

    @Test fun anOffCommittedBeforeTheApplyIsNotOverwritten() {
        val config = config()
        assertTrue(config.setDashboardEntityFilter(false, config.dashboardEntityFilterIds))
        assertFalse(config.lookupApply())
        assertFalse(config.dashboardEntityFilterEnabled)
        assertFalse("calendar.fresh" in config.dashboardEntityFilterIds)
    }

    @Test fun anOffArrivingWhileTheApplyChecksWaitsAndWins() {
        val config = config()
        var off: Thread? = null
        assertTrue(config.commitDashboardEntitySubscription(
            true, listOf("light.control", "calendar.fresh"), applied = true,
            onlyIf = {
                val allowed = unknownEntityReadLookupAllowed(this)
                // The owner's Off is sent after the authority check, before the write.
                off = thread { setDashboardEntityFilter(false, dashboardEntityFilterIds) }
                Thread.sleep(200)
                allowed
            },
        ))
        off!!.join(5_000)
        assertFalse("the Off waited for the transaction, then took effect", config.dashboardEntityFilterEnabled)
    }

    private companion object {
        const val ORIGIN = "http://example.test:8123"
        const val PATH = "/test-dashboard"
    }
}
