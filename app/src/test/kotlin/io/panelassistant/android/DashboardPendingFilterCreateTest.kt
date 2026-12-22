package io.panelassistant.android

import android.content.Intent
import android.os.Handler
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.EntityFilterAppliedAuthority
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.RendererEntityHold
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext

class DashboardPendingFilterCreateTest {
    @Before fun clearOldHold() = RendererEntityHold.ended()
    @After fun clearHold() = RendererEntityHold.ended()

    @Test fun foregroundAndConfigurationReconciliationDoNotConsumePendingRemovals() {
        DashboardRendererRig(prefs = INITIAL).use { rig ->
            acceptPendingRemoval(rig.config)
            val gate = rig.get("entityGate") as DashboardEntityGate
            set(gate, "documentStartSupported", { true })
            val page = RecordingWebView("$ORIGIN/lovelace")
            rig.show(page)
            rig.admitted("lovelace")
            rig.phase = RendererPhase.CONNECTED

            for (intent in listOf(null, Intent())) {
                rig.relaunch(intent)
                assertEquals(SELECTED, rig.config.dashboardEntityFilterIds)
                assertTrue(requireNotNull(rig.config.servedEntityFilterState()).pending)
                assertSame(page, rig.get("web"))
                assertTrue("a removal did not start a reload", page.calls.isEmpty())
            }
            gate.stopLease()
        }
    }

    @Test fun admittedCreateFreshlyPreparesSelectedIdsAndOnlyRegistrationPublishesThem() = runBlocking {
        Fixture().use { fixture ->
            val old = fixture.gate.prepareEntityFilter(fixture.config)
            fixture.gate.configureEntityFilter(fixture.config, old)
            val oldEvidence = requireNotNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease))
            fixture.install()
            assertEquals(hash(SELECTED), oldEvidence()?.hash)
            assertEquals(hash(WANTED), oldEvidence()?.pending)

            val prepared = requireNotNull(fixture.prepare { true })
            assertEquals(WANTED, fixture.config.dashboardEntityFilterIds)
            assertEquals(WANTED, prepared.ids)
            assertFalse(requireNotNull(fixture.config.servedEntityFilterState()).pending)
            assertEquals("selection is not registration", hash(SELECTED), oldEvidence()?.hash)
            assertEquals(hash(WANTED), oldEvidence()?.pending)

            fixture.gate.configureEntityFilter(fixture.config, prepared)
            val freshEvidence = requireNotNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease))
            assertNull(freshEvidence())
            fixture.install()

            assertEquals(2, fixture.scripts.size)
            assertEquals(prepared.script!!.getOrThrow(), fixture.scripts.last())
            assertTrue(fixture.scripts.last().contains("light.keep"))
            assertFalse(fixture.scripts.last().contains("sensor.remove"))
            assertNull(oldEvidence())
            assertEquals(hash(WANTED), freshEvidence()?.hash)
            assertNull(freshEvidence()?.pending)
            freshEvidence.close()
            oldEvidence.close()
        }
    }

    @Test fun theActualCommonActivityCreateSettlesAndConfiguresBeforeItsNativeHold() = runBlocking {
        val activityScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val gateScope = CoroutineScope(Job().apply { cancel() })
        var gateToStop: DashboardEntityGate? = null
        try {
            DashboardRendererRig(prefs = INITIAL, entityGateScope = gateScope, activityScope = activityScope).use { rig ->
                acceptPendingRemoval(rig.config)
                val gate = (rig.get("entityGate") as DashboardEntityGate).also { gateToStop = it }
                set(gate, "documentStartSupported", { true })
                val authority: (EntityFilterTelemetry.Lease) -> EntityFilterAppliedAuthority? = {
                    rig.config.servedEntityFilterState()?.let { EntityFilterAppliedAuthority("server", it.wantedHash) }
                }
                set(gate, "appliedAuthority", authority)
                var registrations = 0
                val register: (DashboardSurface, String, Set<String>) -> Unit = { _, _, _ -> registrations++ }
                set(gate, "registerDocumentStart", register)
                rig.admitted("lovelace")
                val generation = rig.get("rendererGeneration")
                assertTrue(requireNotNull(gate.preparedSignature).contains(hash(SELECTED)))

                // The actual common create must select and reconfigure before this existing hold stops
                // Android construction. A cancelled hold-painter scope keeps this plain JVM off the UI.
                set(gate, "documentStartSupported", { false })
                rig.call("buildCompatibleAndLoad", rig.config, "lovelace")
                requireNotNull(rig.get("rendererCreateJob") as? Job).join()

                assertEquals(WANTED, rig.config.dashboardEntityFilterIds)
                assertFalse(requireNotNull(rig.config.servedEntityFilterState()).pending)
                val selected = gate.prepareEntityFilter(rig.config)
                assertEquals(hash(WANTED), selected.hash)
                assertEquals(selected.signature, gate.preparedSignature)
                assertTrue("unsupported document start holds the fresh create", gate.holdsRenderer(rig.config))
                assertEquals("the native hold prevented WebView creation", generation, rig.get("rendererGeneration"))
                assertEquals(0, registrations)
                val evidence = requireNotNull(gate.captureObserverApplied(gate.entityFilterLease))
                assertNull("selection and fresh preparation are not a registration receipt", evidence())
                evidence.close()
            }
        } finally {
            gateToStop?.stopLease()
            gateScope.cancel()
            activityScope.cancel()
        }
    }

    @Test fun releasedUnfilteredHoldIsNotAdmissionToSettleTheFilteredSet() = runBlocking {
        Fixture().use { fixture ->
            RendererEntityHold.release("filter", 1L, "fixture")
            assertNull(fixture.prepare { true })
            assertEquals(SELECTED, fixture.config.dashboardEntityFilterIds)
            assertTrue(requireNotNull(fixture.config.servedEntityFilterState()).pending)
            assertTrue(fixture.scripts.isEmpty())
        }
    }

    @Test fun failedSelectionPersistencePreparesTheOldSelectionAndKeepsWantedPending() = runBlocking {
        Fixture().use { fixture ->
            fixture.preferences.commitsSucceed.set(false)
            val prepared = requireNotNull(fixture.prepare { true })
            assertEquals(SELECTED, fixture.config.dashboardEntityFilterIds)
            assertEquals(SELECTED, prepared.ids)
            assertTrue(requireNotNull(fixture.config.servedEntityFilterState()).pending)

            fixture.gate.configureEntityFilter(fixture.config, prepared)
            val evidence = requireNotNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease))
            assertNull(evidence())
            fixture.install()
            assertEquals(hash(SELECTED), evidence()?.hash)
            assertEquals(hash(WANTED), evidence()?.pending)
            evidence.close()
        }
    }

    @Test fun supersessionDuringFreshPreparationCannotInstallOrReplaceTheOldDocumentEvidence() = runBlocking {
        val current = AtomicBoolean(true)
        val armed = AtomicBoolean(false)
        Fixture { key, value ->
            if (armed.get() && key == "dashboard_entity_filter_ids" && value == WANTED.joinToString("\n")) {
                current.set(false)
            }
        }.use { fixture ->
            fixture.gate.configureEntityFilter(fixture.config, fixture.gate.prepareEntityFilter(fixture.config))
            val evidence = requireNotNull(fixture.gate.captureObserverApplied(fixture.gate.entityFilterLease))
            fixture.install()
            armed.set(true)

            assertNull(fixture.prepare { current.get() })

            assertFalse("the preparation was superseded", current.get())
            assertEquals("durable selection need not roll back", WANTED, fixture.config.dashboardEntityFilterIds)
            assertEquals("no stale script registered", 1, fixture.scripts.size)
            assertEquals(hash(SELECTED), evidence()?.hash)
            assertEquals(hash(WANTED), evidence()?.pending)
            evidence.close()
        }
    }

    @Test fun aSupersedingWantedSetIsNotSettledUsingTheOlderReadReceipt() = runBlocking {
        val armed = AtomicBoolean(false)
        lateinit var fixture: Fixture
        fixture = Fixture { key, _ ->
            if (key == SERVED_FILTER_WANTED_IDS_KEY && armed.compareAndSet(true, false)) {
                assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(
                    INSTANCE, emptyList(), hash(emptyList()), expectedOrigin = ORIGIN,
                ).status)
            }
        }
        fixture.use {
            armed.set(true)
            val prepared = requireNotNull(fixture.prepare { true })
            assertFalse("the wanted set changed during its read", armed.get())
            assertEquals(SELECTED, prepared.ids)
            assertEquals(SELECTED, fixture.config.dashboardEntityFilterIds)
            assertEquals(emptyList<String>(), fixture.config.servedEntityFilterState()?.wantedIds)
            assertTrue(requireNotNull(fixture.config.servedEntityFilterState()).pending)
            assertTrue(fixture.scripts.isEmpty())
        }
    }

    @Test fun aNewAcceptedSelectionDuringPreparationIsPreparedBeforeRegistration() = runBlocking {
        val armed = AtomicBoolean(false)
        val newest = WANTED + "sensor.new"
        lateinit var fixture: Fixture
        fixture = Fixture { key, value ->
            if (key == "dashboard_entity_filter_ids" && value == WANTED.joinToString("\n") &&
                armed.compareAndSet(true, false)
            ) {
                assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(
                    INSTANCE, newest, hash(newest), expectedOrigin = ORIGIN,
                ).status)
            }
        }
        fixture.use {
            armed.set(true)
            val prepared = requireNotNull(fixture.prepare { true })

            assertFalse("a concurrent accepted addition changed the first preparation input", armed.get())
            assertEquals(newest, fixture.config.dashboardEntityFilterIds)
            assertEquals(newest, prepared.ids)
            assertEquals(hash(newest), prepared.hash)
            fixture.gate.configureEntityFilter(fixture.config, prepared)
            fixture.install()
            assertEquals(1, fixture.scripts.size)
            assertEquals(prepared.script!!.getOrThrow(), fixture.scripts.single())
            assertTrue(fixture.scripts.single().contains("sensor.new"))
            assertFalse(fixture.scripts.single().contains("sensor.remove"))
        }
    }

    @Test fun withdrawnCompatibilityAdmissionDoesNotSettlePendingRemovals() {
        DashboardRendererRig(prefs = INITIAL).use { rig ->
            acceptPendingRemoval(rig.config)
            val generation = rig.get("rendererGeneration")
            rig.set("compatibilityReadyUrl", null)

            rig.call("buildCompatibleAndLoad", rig.config, "lovelace")

            assertEquals(generation, rig.get("rendererGeneration"))
            assertEquals(SELECTED, rig.config.dashboardEntityFilterIds)
            assertTrue(requireNotNull(rig.config.servedEntityFilterState()).pending)
        }
    }

    @Test fun aCreateForASupersededResolvedPathCannotSettleOrOpenANewGeneration() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            DashboardRendererRig(prefs = INITIAL, activityScope = scope).use { rig ->
                acceptPendingRemoval(rig.config)
                val gate = rig.get("entityGate") as DashboardEntityGate
                set(gate, "documentStartSupported", { true })
                rig.admitted("lovelace")
                val generation = rig.get("rendererGeneration")

                rig.call("buildCompatibleAndLoad", rig.config, "superseded-dashboard")
                requireNotNull(rig.get("rendererCreateJob") as? Job).join()

                assertEquals(generation, rig.get("rendererGeneration"))
                assertEquals(SELECTED, rig.config.dashboardEntityFilterIds)
                assertTrue(requireNotNull(rig.config.servedEntityFilterState()).pending)
                gate.stopLease()
            }
        } finally { scope.cancel() }
    }

    @Test fun aForegroundReturnContinuesTheAlreadyAdmittedCreateUnderItsNewPreparationEpoch() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            DashboardRendererRig(prefs = INITIAL, activityScope = scope).use { rig ->
                acceptPendingRemoval(rig.config)
                val gate = rig.get("entityGate") as DashboardEntityGate
                set(gate, "documentStartSupported", { true })
                rig.admitted("lovelace")
                val generation = rig.get("rendererGeneration")
                rig.call("buildCompatibleAndLoad", rig.config, "lovelace")
                val first = requireNotNull(rig.get("rendererCreateJob") as? Job)
                assertEquals(1, dispatcher.queued)

                // onNewIntent supersedes the preparation before dispatching this real reconcile.
                gate.supersedePreparation()
                rig.relaunch(null)

                val successor = requireNotNull(rig.get("rendererCreateJob") as? Job)
                assertNotSame("the old preparation must not strand the admitted create", first, successor)
                assertTrue(first.isCancelled)
                assertFalse(successor.isCancelled)
                assertEquals("one successor continues the admitted create", 2, dispatcher.queued)
                assertEquals(generation, rig.get("rendererGeneration"))
                assertEquals(SELECTED, rig.config.dashboardEntityFilterIds)
                assertTrue(requireNotNull(rig.config.servedEntityFilterState()).pending)
                gate.stopLease()
            }
        } finally {
            scope.cancel()
            dispatcher.drainCancelled()
        }
    }

    @Test fun aPictureThatArrivesWhileTheRebuildPreparesItsFilterCoversTheNewPage() {
        val dispatcher = QueuedDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            DashboardRendererRig(prefs = INITIAL, activityScope = scope).use { rig ->
                acceptPendingRemoval(rig.config)
                val gate = rig.get("entityGate") as DashboardEntityGate
                set(gate, "documentStartSupported", { true })
                rig.install()
                rig.show(RecordingWebView("$ORIGIN/lovelace"))
                rig.admitted("lovelace")
                rig.phase = RendererPhase.CONNECTED

                rig.set("dashboardNativeAssist", true) // the voice service has since stopped
                // The secure bridge does not exist on a plain JVM, so the rebuild stops there and its create is called.
                runCatching { rig.relaunch(null) }
                rig.call("buildCompatibleAndLoad", rig.config, "lovelace")
                assertNull("the old page is gone", rig.get("web"))
                assertTrue("the new one waits for its filter", requireNotNull(rig.get("rendererCreateJob") as? Job).isActive)
                rig.frameRequests.single()(DashboardRendererRig.allocate(android.graphics.Bitmap::class.java))
                val held = rig.covers.single()
                assertTrue(held is DashboardHeldFrame)

                rig.mount(RecordingWebView("$ORIGIN/lovelace"))
                rig.pace("loadStarted", DashboardRendererPacer.INITIAL_HANDSHAKE_MS, BuiltinDashboard.NO_RELOADS_SATISFIED)
                assertSame(held, rig.covers.single())
                assertEquals(0, rig.loadingScreensMade)
                gate.stopLease()
            }
        } finally {
            scope.cancel()
            dispatcher.drainCancelled()
        }
    }

    /** Holds create work before Android construction; cancellation drains it without creating a view. */
    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()
        val queued get() = tasks.size
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.addLast(block) }
        fun drainCancelled() {
            var remaining = 32
            while (tasks.isNotEmpty()) {
                check(remaining-- > 0) { "cancelled create work did not drain" }
                tasks.removeFirst().run()
            }
        }
    }

    private class Fixture(onRead: ((String, String) -> Unit)? = null) : AutoCloseable {
        val preferences = fakePreferences(INITIAL, onGetString = onRead)
        val config = Config(preferences.instance).also(::acceptPendingRemoval)
        val scripts = mutableListOf<String>()
        val gate = DashboardEntityGate(
            activity = DashboardRendererRig.allocate(AppCompatActivity::class.java),
            main = DashboardRendererRig.allocate(Handler::class.java),
            scope = CoroutineScope(Dispatchers.Unconfined),
            statusScreens = DashboardRendererRig.allocate(DashboardStatusScreens::class.java),
            host = object : DashboardEntityGate.Host {
                override val activityOwner = 0L
                override val destroyed = false
                override val screenAwake = true
                override fun buildAndLoad(config: Config) = error("selection must not request a build")
                override fun teardownWeb() = error("selection must not tear down a page")
                override fun reconcile() = error("selection must not recursively reconcile")
            },
            readConfig = { config },
            documentStartSupported = { true },
            appliedAuthority = {
                config.servedEntityFilterState()?.let { EntityFilterAppliedAuthority("server", it.wantedHash) }
            },
            registerDocumentStart = { _, script, origins ->
                assertEquals(setOf(ORIGIN), origins)
                scripts += script
            },
        )

        suspend fun prepare(admit: () -> Boolean) = gate.prepareEntityFilterForCreate(config, INSTANCE, ORIGIN, admit)
        fun install() = gate.installDocumentStartFilter(DashboardRendererRig.allocate(SystemDashboardSurface::class.java), config, setOf(ORIGIN))
        override fun close() = gate.stopLease()
    }

    companion object {
        private const val ORIGIN = DashboardRendererRig.HA
        private const val INSTANCE = "pending-create-instance"
        private val SELECTED = listOf("light.keep", "sensor.remove")
        private val WANTED = listOf("light.keep")
        private val INITIAL = DashboardRendererRig.SIGNED_IN + mapOf(
            "home_dashboard" to "/lovelace", "dashboard_entity_learning" to true,
            "device_local_setup_ever_completed" to true,
        )

        private fun hash(ids: Collection<String>) = EntityFilterProtocol.hash(ids)

        private fun acceptPendingRemoval(config: Config) {
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/lovelace", INSTANCE))
            assertTrue(config.commitDashboardEntitySubscription(true, SELECTED, applied = true))
            assertTrue(config.commitServedEntityFilter(INSTANCE, WANTED, hash(WANTED), expectedOrigin = ORIGIN).pending)
        }

        private fun set(target: Any, field: String, value: Any?) {
            target.javaClass.getDeclaredField(field).apply { isAccessible = true }.set(target, value)
        }
    }
}
