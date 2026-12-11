package io.panelassistant.android

import android.content.ContextWrapper
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterManagement
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterRuntime
import io.panelassistant.android.panelassistant.PanelAssistantSession
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CentralOnlyLegacyHandoverTest {
    @get:Rule val temporary = TemporaryFolder()
    private val strict = BuildConfig.ENTITY_FILTER_CENTRAL_ONLY
    private val origin = "http://192.0.2.10:8123"
    private val uuid = "a".repeat(32)
    private val path = "/test-floor"
    private val instance = EntityLearningProtocol.hash("ha-instance:$uuid")
    private val target = dashboardEntityTargetKey(instance, path)
    private val local = listOf("light.kept", "sensor.no_longer_permitted")

    private fun saved(changes: Map<String, Any> = emptyMap()) = fakePreferences(mapOf(
        "ha_url" to origin, "ha_token" to "sample", "home_dashboard" to "$path/view",
        "dashboard_entity_instance" to instance, "dashboard_entity_instance_uuid" to uuid,
        "dashboard_entity_instance_origin" to origin, "dashboard_entity_dashboard_path" to path,
        "dashboard_entity_filter_instance" to target, "dashboard_entity_applied_instance" to target,
        "dashboard_entity_filter_enabled" to true, "dashboard_entity_filter_ids" to local.joinToString("\n"),
        "dashboard_entity_learning" to true, "dashboard_entity_learning_applied" to true,
        "dashboard_entity_auto_static" to true, "dashboard_entity_auto_runtime" to true,
        "dashboard_entity_overrides" to "+light.kept", "dashboard_entity_override_instance" to target,
    ) + changes)

    private fun session(id: String = uuid, user: String = "b".repeat(32)) = PanelAssistantSession(5, "session", listOf("management", "entity_filter"), "1",
        connection = HaConnectionAdvertisement(id, user, emptyList()), entryId = "entry")

    private fun hello(config: Config, accepted: PanelAssistantSession = session()) = bindAcceptedHello(
        config, HaConnectionRoutes.current(config), accepted, whileFilterSessionCurrent = { it() }) { emptyList() }

    @Test fun liveAutoHelloAdoptsAUrlOwnedSelectionOnlyWhenHistoricalCustodyMatches() = runTest {
        val legacy = EntityLearningProtocol.hash(origin)
        val legacyTarget = dashboardEntityTargetKey(legacy, path)
        for (verifiedRows in listOf(false, true)) {
            val prefs = saved(mapOf(
                "home_dashboard" to "", "dashboard_entity_instance" to legacy, "dashboard_entity_instance_uuid" to "",
                "dashboard_entity_filter_instance" to legacyTarget, "dashboard_entity_applied_instance" to legacyTarget,
            ))
            val config = Config(prefs.instance)
            val accepted = session()
            assertTrue(HaConnectionRoutes.learn(
                config, HaConnectionRoutes.current(config), requireNotNull(accepted.connection), accepted.entryId,
            ))
            val record = config.haConnectionRecord()
            val before = config.dashboardEntityBackupState()
            var checked = false
            val route = HaConnectionRoutes.current(config)
            val resolved = resolveAcceptedFilterHome(
                config, route, accepted, { it() },
                verifyLegacyRows = { old, stable, dashboard, owner, ids ->
                    assertEquals(listOf(legacy, instance, path, record, before.filterIds),
                        listOf(old, stable, dashboard, owner, ids))
                    checked = true
                    verifiedRows
                },
            ) { home, current ->
                assertEquals("", home)
                assertTrue(current())
                EntityLearningProtocol.HomeDashboardResolution(path, EntityLearningProtocol.HomeDashboardSource.USER_DEFAULT)
            }
            assertTrue(checked)
            assertTrue(bindAcceptedHello(
                config, route, accepted, whileFilterSessionCurrent = { it() }, resolvedFilterHome = resolved,
            ) { emptyList() })
            val reloaded = Config(prefs.instance)
            val expected = if (verifiedRows) before.copy(
                instanceKey = instance, instanceUuid = uuid, filterOwner = target, appliedOwner = target,
            ) else before
            assertEquals(expected, reloaded.dashboardEntityBackupState())
            assertEquals(if (strict && !verifiedRows) emptyList() else local, reloaded.dashboardEntityFilterIds)
            if (strict) assertEquals(verifiedRows, reloaded.dashboardEntityFilterEnabled)
            assertNull(reloaded.activeLegacyAutoHoldToken())
            assertFalse(reloaded.dashboardEntityServerManaged)
        }
    }

    @Test fun verifiedAutomaticSelectionIsReadOnlyUntilTheGrantedServerReplacesIt() = checkHandover(true, true)
    @Test fun runtimeOnlyAdditionsSurviveHandover() = checkHandover(false, true)
    @Test fun staticOnlyAdditionsSurviveHandover() = checkHandover(true, false)
    @Test fun disabledAdditionsSurviveHandover() = checkHandover(false, false)

    private fun checkHandover(autoStatic: Boolean, autoRuntime: Boolean) = runTest {
        val prefs = saved(mapOf("dashboard_entity_auto_static" to autoStatic, "dashboard_entity_auto_runtime" to autoRuntime))
        val config = Config(prefs.instance)
        assertEquals(!strict, config.dashboardEntityFilterEnabled)
        assertTrue(hello(config))
        assertTrue(config.dashboardEntityLearningApplied)
        assertTrue(config.dashboardEntityFilterEnabled)
        assertEquals(local, config.dashboardEntityFilterIds)
        assertFalse(config.dashboardEntityServerManaged)
        assertFalse(config.canAcceptFirstServedEntityFilter(target))
        val before = config.dashboardEntityBackupState()
        if (strict) {
            assertFalse(config.commitDashboardEntitySubscription(true, listOf("light.other"), applied = true))
            assertEquals(before, config.dashboardEntityBackupState())
        }
        var changes = 0
        val manager = EntityLearningManager(managerContext(), config, backgroundScope, onFilterChanged = { changes++ })
        val runtime = PanelAssistantEntityFilterRuntime(config, manager, { 0L })
        val lease = EntityFilterTelemetry.started(local, EntityFilterProtocol.hash(local))
        try {
            assertEquals("panel", runtime.appliedAuthority(lease)?.authority)
            assertEquals(EntityFilterProtocol.hash(local), runtime.appliedAuthority(lease)?.wantedHash)
            val handler = runtime.management
            val wanted = listOf(local.first())
            val args = JSONObject().put("hash", EntityFilterProtocol.hash(wanted)).put("entity_ids", JSONArray(wanted))
            args.put("legacy_add_policy", JSONObject().put("auto_static", autoStatic).put("auto_runtime", autoRuntime))
            val binding = handler.captureSession(session())
            assertNotNull(binding)
            val stale = handler.request(PanelAssistantEntityFilterManagement.APPLY, args, binding) { false }
            assertEquals("refused", stale?.outcome)
            assertEquals(before, config.dashboardEntityBackupState())
            val reply = handler.request(PanelAssistantEntityFilterManagement.APPLY, args, binding) { true }
            assertEquals("applied", reply?.outcome)
            assertEquals("server", runtime.appliedAuthority(lease)?.authority)
            assertEquals(EntityFilterProtocol.hash(wanted), runtime.appliedAuthority(lease)?.wantedHash)
            val reopened = Config(prefs.instance)
            assertTrue(reopened.dashboardEntityServerManaged)
            val stored = requireNotNull(reopened.servedEntityFilterState())
            assertEquals(wanted, stored.wantedIds)
            assertEquals(if (strict) wanted else local, stored.embodiedIds)
            assertEquals(stored.embodiedIds, reopened.dashboardEntityFilterIds)
            assertEquals(!strict, stored.pending)
            assertEquals(if (strict) 1 else 0, changes)
            assertEquals(before.overrides, reopened.dashboardEntityBackupState().overrides)
            assertEquals(autoStatic, reopened.dashboardEntityAutoStatic)
            assertEquals(autoRuntime, reopened.dashboardEntityAutoRuntime)
        } finally {
            EntityFilterTelemetry.stop(lease)
            manager.close()
        }
    }

    private fun managerContext(): ContextWrapper {
        val files = temporary.newFolder()
        return object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getFilesDir() = files
            override fun getNoBackupFilesDir() = files
            override fun getDatabasePath(name: String) = File(files, name)
        }
    }

    @Test fun typedReleaseSurvivesRestartOnlyForTheReleasingAccount() = runTest {
        assumeTrue(strict)
        val home = "/lovelace"
        val prefs = saved(mapOf(
            "home_dashboard" to home, "dashboard_entity_dashboard_path" to home, "ha_refresh_token" to "first refresh",
            "dashboard_entity_filter_enabled" to false, "dashboard_entity_learning_applied" to false,
        ))
        val config = Config(prefs.instance)
        assertEquals(ServedEntityFilterStatus.APPLIED, config.commitServedEntityFilter(
            instance, local, EntityFilterProtocol.hash(local), expectedFirstTarget = config.dashboardEntityTargetKey,
        ).status)
        val manager = EntityLearningManager(managerContext(), config, backgroundScope, onFilterChanged = {})
        try {
            val handler = PanelAssistantEntityFilterManagement(config, manager)
            val release = handler.request(PanelAssistantEntityFilterManagement.RELEASE, JSONObject(), handler.captureSession(session())) { true }
            assertEquals("applied", release?.outcome)
        } finally { manager.close() }

        assertTrue(config.setHaRefreshedTokenIfOwned(config.haAuthSnapshot(), "renewed access", 3600L))
        EntityHoldRig(Config(prefs.instance)).use { sameAccount ->
            sameAccount.start()
            assertTrue(sameAccount.admitted.single().startsWith("disabled"))
        }
        config.setHaRefreshToken("second refresh")
        EntityHoldRig(Config(prefs.instance)).use { newAccount ->
            newAccount.start()
            assertTrue("replacement account waits for its own first set", newAccount.admitted.isEmpty())
            assertEquals("server_set", newAccount.shown.single().wire)
        }
    }

    @Test fun filteredHandoverRequiresMatchingAppliedOwnerAccountAndPolicy() {
        val cases = listOf(mapOf("dashboard_entity_learning" to false), mapOf("dashboard_entity_instance_uuid" to "f".repeat(32)),
            mapOf("dashboard_entity_applied_instance" to dashboardEntityTargetKey(instance, "/different")),
            mapOf("dashboard_entity_learning_applied" to false), mapOf("dashboard_entity_initial_activation_pending" to true))
        for (changes in cases) {
            val config = Config(saved(changes).instance)
            val before = config.dashboardEntityBackupState()
            assertTrue(hello(config))
            if (strict) {
                assertFalse(changes.toString(), config.dashboardEntityFilterEnabled)
                assertEquals(emptyList<String>(), config.dashboardEntityFilterIds)
            }
            assertEquals(before, config.dashboardEntityBackupState())
        }
        val prefs = saved()
        val config = Config(prefs.instance)
        assertTrue(hello(config))
        val prior = config.dashboardEntityBackupState()
        assertTrue(config.setHaConnection(origin, "replacement account"))
        assertEquals(!strict, config.dashboardEntityFilterEnabled)
        assertTrue(hello(config, session(user = "d".repeat(32))))
        assertEquals(!strict, config.dashboardEntityFilterEnabled)
        assertEquals(!strict, config.dashboardEntityLearningApplied)
        assertEquals(if (strict) emptyList() else local, config.dashboardEntityFilterIds)
        assertEquals(prior.filterIds, config.dashboardEntityBackupState().filterIds)
        assertEquals(prior.overrides, config.dashboardEntityBackupState().overrides)
        assertEquals(strict, config.canAcceptFirstServedEntityFilter(target))
    }

    @Test fun replacingAConfirmedPanelsAccountRequiresASelectionForItsNewUser() {
        val prefs = saved()
        val config = Config(prefs.instance)
        assertTrue(hello(config))
        val wanted = listOf("sensor.previous_user")
        assertEquals(ServedEntityFilterStatus.APPLIED,
            config.commitServedEntityFilter(instance, wanted, EntityFilterProtocol.hash(wanted)).status)
        assertTrue(config.dashboardEntityServerManaged)
        assertTrue(config.setHaConnection(origin, "replacement user"))
        val reopened = Config(prefs.instance)
        assertEquals(!strict, reopened.dashboardEntityServerManaged)
        if (strict) {
            assertFalse(reopened.dashboardEntityFilterEnabled)
            assertTrue(reopened.dashboardEntityFilterIds.isEmpty())
            assertEquals(wanted, reopened.rawDashboardEntityFilterIds)
            assertTrue(hello(reopened, session(user = "d".repeat(32))))
            assertTrue(reopened.canAcceptFirstServedEntityFilter(target))
            val allowed = listOf("sensor.new_user")
            assertEquals(ServedEntityFilterStatus.APPLIED, reopened.commitServedEntityFilter(
                instance, allowed, EntityFilterProtocol.hash(allowed), expectedFirstTarget = target,
            ).status)
            assertEquals(allowed, reopened.dashboardEntityFilterIds)
        }
    }

    @Test fun credentialOwnerReplacementConservesManualFlagsAndNormalRenewalPreservesAutomaticSelection() {
        for (manual in listOf(mapOf("dashboard_entity_learning" to false), mapOf("dashboard_entity_learning_applied" to false))) {
            val config = Config(saved(manual).instance)
            assertTrue(hello(config))
            val before = config.dashboardEntityBackupState()
            assertTrue(config.setHaConnection(origin, "new user token"))
            assertTrue(hello(config, session(user = "d".repeat(32))))
            assertEquals(manual.toString(), before, config.dashboardEntityBackupState())
        }
        val unspecified = saved().also { it.values.remove("dashboard_entity_learning") }
        val config = Config(unspecified.instance)
        assertTrue(hello(config))
        if (strict) assertFalse(config.dashboardEntityFilterEnabled)
        val prior = config.dashboardEntityBackupState()
        assertTrue(config.setHaConnection(origin, "new user token"))
        assertTrue(hello(config, session(user = "d".repeat(32))))
        assertEquals(prior, config.dashboardEntityBackupState())
        val renewed = Config(saved(mapOf("ha_refresh_token" to "same session")).instance)
        assertTrue(hello(renewed))
        val before = renewed.dashboardEntityBackupState()
        assertTrue(renewed.setHaRefreshedTokenIfOwned(renewed.haAuthSnapshot(), "renewed", 9999L))
        assertTrue(hello(renewed))
        assertTrue(renewed.dashboardEntityFilterEnabled)
        assertEquals(before, renewed.dashboardEntityBackupState())
    }

    @Test fun malformedHistoricalOwnersCannotBindAnUnrelatedInstance() {
        val prefs = saved(mapOf("dashboard_entity_filter_instance" to "2147483647:bad"))
        val config = Config(prefs.instance)
        assertTrue(config.setHaConnection("http://192.0.2.20:8123", "second"))
        assertTrue(hello(config, session("c".repeat(32))))
        assertTrue(config.dashboardEntityInstanceKey.isBlank())
        assertTrue(config.dashboardEntityFilterIds.isEmpty())
        assertEquals(local.joinToString("\n"), config.dashboardEntityBackupState().filterIds)
    }

    @Test fun movingToANewAuthenticatedInstancePreservesButCannotServeForeignRows() {
        val prefs = saved()
        val config = Config(prefs.instance)
        assertTrue(hello(config))
        val previous = config.dashboardEntityBackupState()
        assertTrue(config.setHaConnection("http://192.0.2.20:8123", "second"))
        assertTrue(config.dashboardEntityFilterIds.isEmpty())
        val newUuid = "c".repeat(32)
        assertTrue(hello(config, session(newUuid)))
        val after = config.dashboardEntityBackupState()
        assertEquals(EntityLearningProtocol.hash("ha-instance:$newUuid"), after.instanceKey)
        assertEquals(newUuid, after.instanceUuid)
        assertEquals(previous.filterOwner, after.filterOwner)
        assertEquals(previous.filterIds, after.filterIds)
        assertEquals(previous.appliedOwner, after.appliedOwner)
        assertEquals(previous.overrideOwner, after.overrideOwner)
        assertEquals(previous.overrides, after.overrides)
        assertTrue(config.dashboardEntityFilterIds.isEmpty())
        assertTrue(config.dashboardEntityOverrides.isEmpty())
        assertFalse(config.dashboardEntityLearningApplied)
        assertTrue(config.canAcceptFirstServedEntityFilter(config.dashboardEntityTargetKey))
    }
}
