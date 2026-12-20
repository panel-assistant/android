package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.releaseServedEntityFilter
import io.panelassistant.android.servedEntityFilterState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PanelAssistantEntityFilterRuntimeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun acceptedWantedFactsRemainAvailableWhileConfigAlreadySelectsTheNewSubscription() = runTest {
        val fixture = fixture(backgroundScope)
        val lease = EntityFilterTelemetry.started(IDS, EntityFilterProtocol.hash(IDS))
        try {
            assertEquals("panel", fixture.runtime.appliedAuthority(lease)?.authority)
            val wanted = IDS + "sensor.new"
            val hash = EntityFilterProtocol.hash(wanted)
            assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(INSTANCE, wanted, hash).status)
            assertFalse(requireNotNull(fixture.config.servedEntityFilterState()).pending)
            val facts = requireNotNull(fixture.runtime.appliedAuthority(lease))
            assertEquals("server", facts.authority)
            assertEquals(hash, facts.wantedHash)
            assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.releaseServedEntityFilter(INSTANCE).status)
            assertEquals("panel", fixture.runtime.appliedAuthority(lease)?.authority)
            assertEquals(hash, fixture.runtime.appliedAuthority(lease)?.wantedHash)
        } finally { EntityFilterTelemetry.stop(lease); fixture.manager.close() }
    }

    @Test fun manualAuthorityAndRetiredLeasesCannotBecomeServerFacts() = runTest {
        val fixture = fixture(backgroundScope, automatic = false)
        val lease = EntityFilterTelemetry.started(IDS, EntityFilterProtocol.hash(IDS))
        try {
            assertEquals("manual", fixture.runtime.appliedAuthority(lease)?.authority)
            assertEquals(EntityFilterProtocol.hash(IDS), fixture.runtime.appliedAuthority(lease)?.wantedHash)
            val replacement = EntityFilterTelemetry.stopped()
            assertNull(fixture.runtime.appliedAuthority(lease))
            assertEquals("manual", fixture.runtime.appliedAuthority(replacement)?.authority)
            EntityFilterTelemetry.stop(replacement)
        } finally { EntityFilterTelemetry.stop(lease); fixture.manager.close() }
    }

    private fun fixture(scope: CoroutineScope, automatic: Boolean = true): Fixture {
        val config = Config(fakePreferences(initial = mapOf(
            "ha_url" to ORIGIN, "home_dashboard" to "/office", "dashboard_entity_learning" to automatic,
        )).instance)
        assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office", INSTANCE))
        assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
        val directory = temporary.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun getApplicationContext() = this
        }
        val manager = EntityLearningManager(context, config, scope, onFilterChanged = {})
        return Fixture(config, manager, PanelAssistantEntityFilterRuntime(config, manager, { 0L }))
    }

    private data class Fixture(val config: Config, val manager: EntityLearningManager, val runtime: PanelAssistantEntityFilterRuntime)

    private companion object {
        const val ORIGIN = "https://ha.example"
        const val INSTANCE = "runtime-instance"
        val IDS = listOf("light.one")
    }
}
