package io.panelassistant.android.panelassistant

import android.content.ContextWrapper
import io.panelassistant.android.Config
import io.panelassistant.android.FakePreferences
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.ServedEntityFilterResult
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.commitDashboardEntityPromotionPolicy
import io.panelassistant.android.commitDashboardEntityEvidenceReset
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityCatalogStore
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.entityLearningHold
import io.panelassistant.android.dashboardEntityFilterEnabled
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityLearningApplied
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.releaseServedEntityFilter
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.setDashboardEntityFilter
import io.panelassistant.android.setDashboardEntityOverrides
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

class PanelAssistantEntityFilterManagementAdmissionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun anUnguardedEmptyApplyCannotReleaseTheLearningHold() = runTest {
        Fixture(backgroundScope, configureFilter = {}).use { fixture ->
            assertTrue(entityLearningHold(fixture.config))
            assertFalse(fixture.config.dashboardEntityLearningApplied)
            val before = fixture.preferences.values.toMap()

            fixture.requests.onRequest(apply("first-empty", emptyList()))
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            val reloaded = Config(fixture.preferences.instance)
            assertFalse(reloaded.dashboardEntityFilterEnabled)
            assertFalse(reloaded.dashboardEntityLearningApplied)
            assertTrue(entityLearningHold(reloaded))
            assertNull(reloaded.servedEntityFilterState())
            assertEquals(before, fixture.preferences.values)
            assertEquals(0, fixture.rendererChanges)
            fixture.assertCatalogueUnopened()
        }
    }

    @Test fun anOrdinaryApplyQueuedBeforeAClearResetCannotSelectTheFirstFilter() = runTest {
        val overrides = mapOf("light.office" to "pinned", "sensor.office" to "forced_exclude")
        Fixture(backgroundScope).use { fixture ->
            assertTrue(fixture.config.dashboardEntityFilterEnabled)
            fixture.requests.onRequest(apply("queued-ordinary", listOf("light.office")))
            assertTrue(fixture.config.commitDashboardEntityEvidenceReset(clearFilter = true))
            assertTrue(fixture.config.setDashboardEntityOverrides(overrides))
            val afterReset = fixture.preferences.values.toMap()
            assertFalse(fixture.config.dashboardEntityFilterEnabled)
            assertFalse(fixture.config.dashboardEntityLearningApplied)

            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            assertEquals(afterReset, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            assertEquals(0, fixture.rendererChanges)
            fixture.assertCatalogueUnopened()
        }
    }

    @Test fun anAlreadyAppliedButInactiveFilterDoesNotQualifyAsAFirstSelection() = runTest {
        Fixture(backgroundScope).use { fixture ->
            assertTrue(fixture.config.setDashboardEntityFilter(false, IDS))
            assertTrue(fixture.config.dashboardEntityLearningApplied)
            val before = fixture.config.dashboardEntityBackupState()

            fixture.requests.onRequest(apply("inactive-applied"))
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            assertEquals(before, fixture.config.dashboardEntityBackupState())
            assertEquals(0, fixture.rendererChanges)
        }
    }

    @Test fun handoverRechecksEachLegacySwitchAfterTheRequestWasQueued() = runTest {
        for (changeStatic in listOf(false, true)) {
            Fixture(backgroundScope).use { fixture ->
                val static = !changeStatic
                val runtime = changeStatic
                assertTrue(fixture.config.commitDashboardEntityPromotionPolicy(static, runtime, null, true))
                val request = apply("queued-policy", OTHER_IDS)
                requireNotNull(request.args).put("legacy_add_policy", legacyPolicy(static, runtime))
                fixture.requests.onRequest(request)
                // Change exactly one switch through its normal writer while application is pending.
                assertTrue(fixture.config.commitDashboardEntityPromotionPolicy(true, true, null, true))
                val before = fixture.preferences.values.toMap()
                runCurrent()

                assertEquals("not_commandable", requireNotNull(fixture.answer()).getString("code"))
                assertEquals(before, fixture.preferences.values)
                assertNull(Config(fixture.preferences.instance).servedEntityFilterState())
                assertEquals(0, fixture.rendererChanges)
            }
        }
    }

    @Test fun bothSplitPoliciesHandOverAndServerReconciliationKeepsItsExistingAdmission() = runTest {
        for (static in listOf(false, true)) {
            Fixture(backgroundScope).use { fixture ->
                assertTrue(fixture.config.commitDashboardEntityPromotionPolicy(static, !static, null, true))
                val first = apply("first-policy")
                requireNotNull(first.args).put("legacy_add_policy", legacyPolicy(static, !static))
                fixture.requests.onRequest(first)
                runCurrent()
                assertEquals("applied", requireNotNull(fixture.answer()).getString("outcome"))
                assertEquals(IDS, Config(fixture.preferences.instance).servedEntityFilterState()?.wantedIds)

                val repeat = apply("already-server")
                requireNotNull(repeat.args).put("legacy_add_policy", legacyPolicy(!static, static))
                fixture.requests.onRequest(repeat)
                runCurrent()
                assertEquals("applied", requireNotNull(fixture.answer()).getString("outcome"))
                assertEquals(0, fixture.rendererChanges)

                // Re-enter panel authority through the same persistent release transaction. This
                // fixture leaves the post-release Android catalogue/scheduler to its own callers.
                assertEquals(ServedEntityFilterStatus.APPLIED,
                    fixture.config.releaseServedEntityFilter(INSTANCE, expectedOrigin = ORIGIN).status)
                assertNull(Config(fixture.preferences.instance).servedEntityFilterState())
                fixture.requests.onRequest(repeat.copy(commandId = "new-handover"))
                runCurrent()
                assertEquals("not_commandable", requireNotNull(fixture.answer()).getString("code"))
                assertNull(fixture.config.servedEntityFilterState())
            }
        }
    }

    @Test fun malformedLegacyAddPoliciesRefuseBeforeAnyAuthorityOrRendererChange() = runTest {
        val invalid = listOf(JSONObject.NULL, JSONArray(), JSONObject().put("auto_static", true),
            legacyPolicy(true, false).put("unknown", false), legacyPolicy(true, false).put("auto_static", "true"),
            legacyPolicy(true, false).put("auto_runtime", 1))
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.preferences.values.toMap()
            for ((index, policy) in invalid.withIndex()) {
                val request = apply("invalid-policy-$index")
                requireNotNull(request.args).put("legacy_add_policy", policy)
                fixture.requests.onRequest(request)
                runCurrent()
                assertEquals("invalid_value", requireNotNull(fixture.answer()).getString("code"))
                assertEquals(before, fixture.preferences.values)
                assertEquals(0, fixture.rendererChanges)
            }
        }
    }

    private fun legacyPolicy(static: Boolean, runtime: Boolean) =
        JSONObject().put("auto_static", static).put("auto_runtime", runtime)

    @Test fun equalIdsHandOverThroughTheManagementCarrierWithoutRendererChange() = runTest {
        Fixture(backgroundScope).use { fixture ->
            fixture.requests.onRequest(apply("handover"))
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("handover", answer.getString("command_id"))
            assertEquals("applied", answer.getString("outcome"))
            assertFalse(answer.getJSONObject("result").getBoolean("pending"))
            assertEquals(IDS, fixture.config.dashboardEntityFilterIds)
            assertEquals(IDS, requireNotNull(fixture.config.servedEntityFilterState()).wantedIds)
            assertEquals(0, fixture.rendererChanges)
            fixture.assertCatalogueUnopened()
        }
    }

    @Test fun aRepeatedCommandIdReplaysItsAnswerInsteadOfApplyingChangedArguments() = runTest {
        Fixture(backgroundScope).use { fixture ->
            fixture.requests.onRequest(apply("once"))
            runCurrent()
            val first = requireNotNull(fixture.answer())
            val confirmed = fixture.preferences.values.toMap()

            fixture.requests.onRequest(apply("once", listOf("sensor.foreign")))
            runCurrent()

            val repeated = requireNotNull(fixture.answer())
            assertEquals(first.getString("command_id"), repeated.getString("command_id"))
            assertEquals(first.getString("outcome"), repeated.getString("outcome"))
            assertEquals(first.getJSONObject("result").toString(), repeated.getJSONObject("result").toString())
            assertEquals(confirmed, fixture.preferences.values)
            assertEquals(IDS, requireNotNull(fixture.config.servedEntityFilterState()).wantedIds)
            assertEquals(0, fixture.rendererChanges)
        }
    }

    @Test fun aRequestFromAnotherSessionHasNoAnswerOrConfigurationEffect() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.preferences.values.toMap()
            fixture.requests.onRequest(apply("stale", session = "old-session"))
            runCurrent()

            assertNull(fixture.answer())
            assertEquals(before, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            fixture.assertCatalogueUnopened()
        }
    }

    @Test fun eachRequiredGrantIsCheckedBeforeTheTypedHandlerCanWrite() = runTest {
        for (grants in listOf(listOf("management"), listOf("entity_filter"))) {
            Fixture(backgroundScope, grants).use { fixture ->
                val before = fixture.preferences.values.toMap()
                fixture.requests.onRequest(apply("ungranted"))
                runCurrent()

                val answer = requireNotNull(fixture.answer())
                assertEquals("refused", answer.getString("outcome"))
                assertEquals("not_commandable", answer.getString("code"))
                assertEquals(before, fixture.preferences.values)
                assertNull(fixture.config.servedEntityFilterState())
                fixture.assertCatalogueUnopened()
            }
        }
    }

    @Test fun aBrowserOriginCannotUseTheNativeApplyEvenWhenTheSessionHasBothGrants() = runTest {
        Fixture(backgroundScope).use { fixture ->
            val before = fixture.preferences.values.toMap()
            fixture.requests.onRequest(apply("browser").copy(origin = PanelAssistantRelayOrigin("admin", "tab")))
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            assertEquals(before, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            fixture.assertCatalogueUnopened()
        }
    }

    @Test fun anApplyQueuedBehindConfigCannotCommitAfterItsDeadline() = queuedRequest(APPLY, close = false)

    @Test fun aReleaseQueuedBehindConfigCannotCommitAfterItsDeadline() = queuedRequest(RELEASE, close = false)

    @Test fun anApplyQueuedBehindConfigCannotCommitAfterItsSessionCloses() = queuedRequest(APPLY, close = true)

    @Test fun aReleaseQueuedBehindConfigCannotCommitAfterItsSessionCloses() = queuedRequest(RELEASE, close = true)

    @Test fun managerApplyQueuedAtConfigLockRechecksAdmissionBeforePublishing() = queuedManager(APPLY)

    @Test fun managerReleaseQueuedAtConfigLockRechecksAdmissionBeforePublishing() = queuedManager(RELEASE)

    @Test fun oldSessionMovesHaInstanceBeforeApplyCannotHandoverTheNewInstance() =
        requestAfterHaMove(APPLY, OTHER_UUID)

    @Test fun oldSessionMovesHaInstanceBeforeReleaseCannotReleaseTheNewInstance() =
        requestAfterHaMove(RELEASE, OTHER_UUID)

    @Test fun oldSessionMovesOriginBeforeApplyCannotHandoverEvenTheSameInstance() =
        requestAfterHaMove(APPLY, UUID)

    @Test fun aSessionWithoutAcceptedHaIdentityCannotHandoverTheConfiguredInstance() = runTest {
        Fixture(backgroundScope, connection = null).use { fixture ->
            val before = fixture.preferences.values.toMap()
            fixture.requests.onRequest(apply("unidentified"))
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            assertEquals(before, fixture.preferences.values)
            assertNull(fixture.config.servedEntityFilterState())
            fixture.assertCatalogueUnopened()
        }
    }

    private fun requestAfterHaMove(operation: String, uuid: String) = runTest {
        Fixture(backgroundScope).use { fixture ->
            fixture.requests.onRequest(if (operation == APPLY) apply("old-ha") else release("old-ha"))
            val movedInstance = EntityLearningProtocol.hash("ha-instance:$uuid")
            assertTrue(fixture.config.setHaConnection(OTHER_ORIGIN, ""))
            assertEquals(movedInstance, fixture.config.prepareDashboardEntityInstance(OTHER_ORIGIN, "/office-panel", movedInstance))
            assertTrue(fixture.config.adoptDashboardEntityInstance(OTHER_ORIGIN, "/office-panel", uuid, movedInstance, movedInstance))
            assertTrue(fixture.config.commitDashboardEntitySubscription(true, OTHER_IDS, applied = true))
            if (operation == RELEASE) {
                assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(
                    movedInstance, OTHER_IDS, EntityFilterProtocol.hash(OTHER_IDS), expectedOrigin = OTHER_ORIGIN,
                ).status)
            }
            val before = fixture.preferences.values.toMap()
            runCurrent()

            val answer = requireNotNull(fixture.answer())
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("not_commandable", answer.getString("code"))
            assertEquals(before, fixture.preferences.values)
            assertEquals(OTHER_IDS, fixture.config.dashboardEntityFilterIds)
            if (operation == RELEASE) {
                assertEquals(OTHER_IDS, requireNotNull(fixture.config.servedEntityFilterState()).wantedIds)
            } else {
                assertNull(fixture.config.servedEntityFilterState())
            }
            assertEquals(0, fixture.rendererChanges)
            fixture.assertCatalogueUnopened()
        }
    }

    private fun queuedManager(operation: String) {
        val worker = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "entity-filter-manager-final-admission").also(worker::set)
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            Fixture(scope).use { fixture ->
                if (operation == RELEASE) {
                    assertEquals(ServedEntityFilterStatus.APPLIED, fixture.config.commitServedEntityFilter(
                        INSTANCE, IDS, EntityFilterProtocol.hash(IDS), expectedOrigin = ORIGIN,
                    ).status)
                }
                val before = fixture.preferences.values.toMap()
                val admitted = AtomicBoolean(true)
                val completion = fixture.config.synchronizedTransaction {
                    val pending = executor.submit<Result<ServedEntityFilterResult>> {
                        runCatching {
                            if (operation == APPLY) {
                                fixture.manager.applyServedFilter(
                                    INSTANCE, IDS, EntityFilterProtocol.hash(IDS), expectedOrigin = ORIGIN, admit = admitted::get,
                                )
                            } else {
                                fixture.manager.releaseServedFilter(INSTANCE, expectedOrigin = ORIGIN, admit = admitted::get)
                            }
                        }
                    }
                    // The actual manager has passed its own admission and waits on Config's final lock.
                    awaitBlocked(worker)
                    admitted.set(false)
                    pending
                }.get(5, TimeUnit.SECONDS)

                assertEquals(before, fixture.preferences.values)
                assertEquals(0, fixture.rendererChanges)
                fixture.assertCatalogueUnopened()
                assertEquals(ServedEntityFilterStatus.EXPIRED, completion.getOrThrow().status)
            }
        } finally {
            scope.cancel()
            dispatcher.close()
            executor.shutdownNow()
            assertTrue("The bounded manager worker must finish", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun queuedRequest(operation: String, close: Boolean) {
        val worker = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "entity-filter-management-admission").also(worker::set)
        }
        val dispatcher = executor.asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            Fixture(scope).use { fixture ->
                if (operation == RELEASE) {
                    fixture.config.commitServedEntityFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS))
                    assertNotNull(fixture.config.servedEntityFilterState())
                }
                val before = fixture.preferences.values.toMap()
                fixture.config.synchronizedTransaction {
                    fixture.requests.onRequest(if (operation == APPLY) apply("queued") else release("queued"))
                    // The real request worker must queue on the held Config transaction before admission changes.
                    awaitBlocked(worker)
                    if (close) fixture.requests.close() else fixture.now.set(DEADLINE_MS + 1)
                }
                // A FIFO marker joins the inline request after its Config lock has been released.
                executor.submit {}.get(5, TimeUnit.SECONDS)

                assertEquals(before, fixture.preferences.values)
                assertEquals(0, fixture.rendererChanges)
                fixture.assertCatalogueUnopened()
                val answer = fixture.answer()
                if (!close || answer != null) {
                    assertNotNull(answer)
                    assertEquals("refused", requireNotNull(answer).getString("outcome"))
                    assertEquals("expired", answer.getString("code"))
                }
            }
        } finally {
            scope.cancel()
            dispatcher.close()
            executor.shutdownNow()
            assertTrue("The bounded management worker must finish", executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    private fun awaitBlocked(worker: AtomicReference<Thread>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (worker.get()?.state == Thread.State.BLOCKED) return
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
        }
        throw AssertionError("Management request did not queue behind the held Config transaction")
    }

    private inner class Fixture(
        scope: CoroutineScope,
        grants: List<String> = listOf("management", "entity_filter"),
        connection: HaConnectionAdvertisement? = HaConnectionAdvertisement(UUID, USER_UUID, listOf(ORIGIN)),
        configureFilter: Config.() -> Unit = { assertTrue(commitDashboardEntitySubscription(true, IDS, applied = true)) },
    ) : AutoCloseable {
        val preferences: FakePreferences = fakePreferences(initial = mapOf(
            "panel_id" to "management-admission",
            "friendly_name" to "Management admission",
            "ha_url" to ORIGIN,
            "home_dashboard" to "/office-panel",
            "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        val now = AtomicLong()
        private val directory = temporary.newFolder()
        var rendererChanges = 0
            private set
        val manager: EntityLearningManager
        val requests: PanelAssistantManagementRequests

        init {
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office-panel", INSTANCE))
            assertTrue(config.adoptDashboardEntityInstance(ORIGIN, "/office-panel", UUID, INSTANCE, INSTANCE))
            config.configureFilter()
            manager = EntityLearningManager(context(directory), config, scope, onFilterChanged = { rendererChanges++ })
            val handler = PanelAssistantEntityFilterManagement(config, manager)
            val management = PanelAssistantManagement.of(
                read = { error("Entity-filter management must not read a status snapshot") },
                write = { _, _ -> error("Entity-filter management must not use generic settings") },
                entityFilters = handler,
                serve = { _, _, _ -> error("Entity-filter management must not fall through to generic routes") },
            )
            requests = PanelAssistantManagementRequests(
                scope, management, PanelAssistantSession(5, SESSION, grants, "1", connection = connection), now::get,
            )
        }

        fun answer(): JSONObject? = requests.next(1)?.let(::JSONObject)

        fun assertCatalogueUnopened() {
            assertTrue(directory.listFiles().orEmpty().none { it.name == EntityCatalogStore.DATABASE_NAME })
        }

        override fun close() {
            requests.close()
            manager.close()
        }
    }

    private fun context(directory: File) = object : ContextWrapper(null) {
        override fun getFilesDir(): File = directory
        override fun getNoBackupFilesDir(): File = directory
        override fun getDatabasePath(name: String): File = File(directory, name)
        override fun getApplicationContext() = this
    }

    private fun apply(command: String, ids: List<String> = IDS, session: String = SESSION) =
        PanelAssistantSessionEvent.Manage(
            command, session, APPLY, null, DEADLINE_MS,
            JSONObject().put("entity_ids", JSONArray(ids)).put("hash", EntityFilterProtocol.hash(ids)),
        )

    private fun release(command: String) =
        PanelAssistantSessionEvent.Manage(command, SESSION, RELEASE, null, DEADLINE_MS, JSONObject())

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val OTHER_ORIGIN = "http://other-ha.test"
        const val UUID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val OTHER_UUID = "cccccccccccccccccccccccccccccccc"
        const val USER_UUID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val SESSION = "current-session"
        const val APPLY = "entity_filter.apply"
        const val RELEASE = "entity_filter.release"
        const val DEADLINE_MS = 1_000L
        val IDS = listOf("light.office", "sensor.office")
        val OTHER_IDS = listOf("light.other", "sensor.other")
        val INSTANCE = EntityLearningProtocol.hash("ha-instance:$UUID")
    }
}
