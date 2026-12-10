package io.panelassistant.android.dashboard

import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The policy every unknown-read lookup step checks, on a real Config over stand-in preferences. */
class UnknownEntityReadPolicyTest {
    private val applied = mapOf<String, Any?>(
        "ha_url" to "http://homeassistant.local:8123",
        "dashboard_entity_filter_enabled" to true,
        "dashboard_entity_filter_ids" to "light.control",
        "dashboard_entity_learning" to true,
        "dashboard_entity_learning_applied" to true,
        "dashboard_entity_auto_runtime" to true,
        "dashboard_entity_auto_static" to true,
    )

    private fun config(values: Map<String, Any?>) = Config(fakePreferences(values).instance)

    @Test fun anAppliedAutomaticFilterAllowsALookup() {
        assertTrue(unknownEntityReadLookupAllowed(config(applied)))
    }

    @Test fun theOwnerTurningTheFilterOffStopsALookupEvenWithTheAppliedLatchKept() {
        assertFalse(unknownEntityReadLookupAllowed(config(applied + ("dashboard_entity_filter_enabled" to false))))
    }

    @Test fun noAutomaticModeMeansNoLookup() {
        assertFalse(unknownEntityReadLookupAllowed(config(applied + mapOf(
            "dashboard_entity_auto_runtime" to false, "dashboard_entity_auto_static" to false))))
    }

    @Test fun aLookupScanThatLosesItsRouteRetriesOnceAsALookup() {
        val retry = entityLearningRerunAfterFailure(EntityLearningRouteChanged(), UNKNOWN_READ_SYNC)
        assertTrue("the retry keeps lookup authority", retry != null && isUnknownReadSync(retry))
        assertTrue(entityLearningRerunAfterFailure(EntityLearningRouteChanged(), retry!!) == null)
        assertFalse(isUnknownReadSync(entityLearningRerunAfterFailure(EntityLearningRouteChanged(), "manual")!!))
    }

    @Test fun aLookupScanOrItsRetryMayNotRunOnceTheFilterIsOffButOtherScansMay() {
        val off = config(applied + ("dashboard_entity_filter_enabled" to false))
        assertFalse(lookupScanMayRun(UNKNOWN_READ_SYNC, off))
        assertFalse(lookupScanMayRun(UNKNOWN_READ_ROUTE_RETRY, off))
        assertTrue(lookupScanMayRun("manual", off))
        assertTrue(lookupScanMayRun(UNKNOWN_READ_SYNC, config(applied)))
    }
}
