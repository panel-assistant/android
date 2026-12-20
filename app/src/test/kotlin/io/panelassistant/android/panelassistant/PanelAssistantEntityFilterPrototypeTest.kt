package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.FakePreferences
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.sensors.HaApiSessionProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantEntityFilterPrototypeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun disabledSelectionDoesNotExposeRuntimeOrDocumentOwners() {
        assertNull(PanelAssistantEntityFilterPrototype.runtimeFactory(enabled = false))
        assertNull(PanelAssistantEntityFilterPrototype.captureDependencies(enabled = false))
    }

    @Test fun defaultSelectionUsesThePackagedBuildFlag() {
        assertEquals(BuildConfig.ENTITY_FILTER_PROTOTYPE, PanelAssistantEntityFilterPrototype.runtimeFactory() != null)
        assertEquals(BuildConfig.ENTITY_FILTER_PROTOTYPE, PanelAssistantEntityFilterPrototype.captureDependencies() != null)
    }

    @Test fun enabledRuntimeFactoryUsesTheSuppliedConfigurationAndManagerWithoutOpeningTransport() = runTest {
        val config = Config(fakePreferences(mapOf("dashboard_entity_learning" to false)).instance)
        assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
        val directory = temporary.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir() = directory
            override fun getNoBackupFilesDir() = directory
            override fun getDatabasePath(name: String) = File(directory, name)
            override fun getApplicationContext() = this
        }
        val manager = EntityLearningManager(context, config, backgroundScope, onFilterChanged = {})
        var credentialReads = 0
        val blobs = PanelAssistantBlobs(HaApiSessionProvider { credentialReads++; error("construction must not open transport") })
        val lease = EntityFilterTelemetry.started(IDS, EntityFilterProtocol.hash(IDS))
        val runtime = requireNotNull(PanelAssistantEntityFilterPrototype.runtimeFactory(enabled = true))
            .invoke(config, manager, { testScheduler.currentTime }, blobs)
        try {
            assertEquals(EntityFilterAppliedAuthority("manual", EntityFilterProtocol.hash(IDS)), runtime.appliedAuthority(lease))
            assertEquals(0, credentialReads)
        } finally {
            EntityFilterTelemetry.stop(lease)
            runtime.loads.close()
            manager.close()
        }
    }

    @Test fun enabledDocumentSupplierResolvesTheCurrentPairedPublicationOnlyAtInvocation() = runTest {
        PanelAssistantFilterObserverRuntime.install(null)
        var credentialReads = 0
        var authorityReads = 0
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider { credentialReads++; error("selection must not open transport") },
            connector = PanelAssistantTransportConnector { _, _ -> error("selection must not connect") },
            workerDispatcher = StandardTestDispatcher(testScheduler),
            observeForHello = { error("selection must not observe") },
        )
        val publication = PanelAssistantFilterObserverRuntime.Publication(owner, appliedAuthority = {
            authorityReads++
            EntityFilterAppliedAuthority("panel", null)
        }) { true }
        try {
            val captured = requireNotNull(PanelAssistantEntityFilterPrototype.captureDependencies(enabled = true))
            assertNull(captured())
            PanelAssistantFilterObserverRuntime.install(publication)
            assertSame(PanelAssistantFilterObserverRuntime.captureDependencies(), captured())
            assertNotNull(captured())
            PanelAssistantFilterObserverRuntime.uninstall(publication)
            assertNull(captured())
            assertEquals(0, authorityReads)
            assertEquals(0, credentialReads)
        } finally {
            PanelAssistantFilterObserverRuntime.install(null)
            owner.close()
            runCurrent()
        }
    }

    private companion object {
        const val ORIGIN = "https://ha.example"
        const val INSTANCE = "prototype-instance"
        val IDS = listOf("light.prototype")
        val WANTED = IDS + "sensor.accepted"
    }
}
