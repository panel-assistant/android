package io.panelassistant.android

import io.panelassistant.android.config.ConfigHash
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.FakeSystemEnv
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.http.AcceptedConfigTransaction
import io.panelassistant.android.http.ApplyAcceptedResult
import io.panelassistant.android.http.ConfigValueProjection
import io.panelassistant.android.http.RevisionStore
import io.panelassistant.android.http.planEntityBackup
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.util.RendererPreparationState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ConfigServedEntityFilterBoundaryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun oldPreferenceRollbackCannotEraseEqualSetServerHandover() {
        val preferences = preparedPreferences()
        val localWriter = Config(preferences.instance)
        val rollback = localWriter.dashboardEntityBackupState()
        val serverWriter = Config(preferences.instance)

        val accepted = serverWriter.commitServedEntityFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS))
        assertEquals(ServedEntityFilterStatus.APPLIED, accepted.status)
        assertTrue(accepted.changed)
        assertFalse(accepted.streamChanged)
        val confirmed = serverWriter.dashboardEntityBackupState()
        val served = requireNotNull(serverWriter.servedEntityFilterState())

        assertFalse(localWriter.restoreDashboardEntityEvidencePreferences(rollback))

        assertEquals(confirmed, serverWriter.dashboardEntityBackupState())
        assertEquals(served, Config(preferences.instance).servedEntityFilterState())
        assertEquals(IDS, localWriter.dashboardEntityFilterIds)
        assertFalse(localWriter.commitDashboardEntitySubscription(true, listOf("light.stale"), applied = true))
        assertEquals(confirmed, serverWriter.dashboardEntityBackupState())
    }

    @Test fun acceptedRestoreRevisionBecomesStaleOnAuthorityOnlyHandover() = runBlocking {
        val preferences = preparedPreferences()
        val config = Config(preferences.instance)
        val projection = projection(config)
        val transaction = transaction(config, projection)
        val localState = config.dashboardEntityBackupState()
        val localRevision = ConfigHash.of(projection.revisionValues())

        val unchanged = transaction.applyAccepted(
            emptyMap(), expectedRevision = localRevision, entityState = localState, admit = { true },
        )
        assertTrue(unchanged is ApplyAcceptedResult.Applied)
        assertEquals(localState, config.dashboardEntityBackupState())
        assertEquals(localRevision, ConfigHash.of(projection.revisionValues()))

        val accepted = Config(preferences.instance).commitServedEntityFilter(
            INSTANCE, IDS, EntityFilterProtocol.hash(IDS),
        )
        assertEquals(ServedEntityFilterStatus.APPLIED, accepted.status)
        assertFalse(accepted.streamChanged)
        assertEquals(IDS, config.dashboardEntityFilterIds)
        val confirmed = config.dashboardEntityBackupState()
        val served = requireNotNull(config.servedEntityFilterState())

        val stale = transaction.applyAccepted(
            emptyMap(), expectedRevision = localRevision, entityState = localState, admit = { true },
        )

        assertEquals(ApplyAcceptedResult.Stale, stale)
        assertEquals(confirmed, config.dashboardEntityBackupState())
        assertEquals(served, Config(preferences.instance).servedEntityFilterState())
    }

    @Test fun explicitLegacyBackupRestoreClearsServedCustodyWithItsWholeLocalState() {
        val preferences = preparedPreferences()
        val config = Config(preferences.instance)
        val serverIds = IDS + "switch.server_only"
        assertEquals(
            ServedEntityFilterStatus.APPLIED,
            config.commitServedEntityFilter(INSTANCE, serverIds, EntityFilterProtocol.hash(serverIds)).status,
        )
        val confirmed = config.dashboardEntityBackupState()
        assertEquals(serverIds, requireNotNull(config.servedEntityFilterState()).wantedIds)
        val target = dashboardEntityTargetKey(INSTANCE, DASHBOARD)
        val legacy = planEntityBackup(JSONObject()
            .put("instance_key", INSTANCE)
            .put("instance_origin", ORIGIN)
            .put("instance_uuid", "")
            .put("dashboard_path", DASHBOARD)
            .put("filter_ids", "light.restored")
            .put("filter_enabled", true)
            .put("filter_owner", target)
            .put("learning_applied", true)
            .put("applied_owner", target)
            .put("overrides", "+sensor.archived_orphan")
            .put("override_owner", target))

        val editor = config.editor()
        config.stageDashboardEntityBackupState(editor, legacy)
        assertEquals(confirmed, config.dashboardEntityBackupState())
        assertTrue(config.commit(editor))

        val reloaded = Config(preferences.instance)
        assertEquals(legacy, reloaded.dashboardEntityBackupState())
        assertNull(reloaded.servedEntityFilterState())
        assertEquals(listOf("light.restored"), reloaded.dashboardEntityFilterIds)
        assertEquals(mapOf("sensor.archived_orphan" to "pinned"), reloaded.dashboardEntityOverrides)
        assertTrue(reloaded.commitDashboardEntitySubscription(true, listOf("light.after_restore"), applied = true))
        assertEquals(listOf("light.after_restore"), reloaded.dashboardEntityFilterIds)
    }

    private fun preparedPreferences(): FakePreferences {
        val preferences = fakePreferences(initial = mapOf(
            "panel_id" to "served-boundary-panel",
            "friendly_name" to "Served boundary panel",
            "ha_url" to ORIGIN,
            "home_dashboard" to DASHBOARD,
            "dashboard_entity_learning" to true,
        ))
        val config = Config(preferences.instance)
        assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, DASHBOARD, INSTANCE))
        assertTrue(config.commitDashboardEntitySubscription(true, IDS, applied = true))
        assertTrue(config.setDashboardEntityOverrides(mapOf("sensor.orphan" to "pinned")))
        return preferences
    }

    private fun projection(config: Config) = ConfigValueProjection(
        config = config,
        configLiveValues = { emptyMap() },
        renderedLiveValues = { emptyMap() },
        pendingLiveSettings = { emptyMap() },
        stalledLiveSettings = { emptySet() },
        proximityJson = { "{}" },
        powerSafetyJson = { "{}" },
        haAreaCatalogJson = { "{}" },
    )

    private fun transaction(config: Config, projection: ConfigValueProjection) = AcceptedConfigTransaction(
        config = config,
        revisions = RevisionStore(temporary.newFolder("revisions")),
        rendererPreparation = RendererPreparationCoordinator(
            builtinPackage = SystemController.BUILTIN_DASHBOARD,
            state = { RendererPreparationState("external.home", ORIGIN) },
            borrow = { error("No renderer settings are borrowed by an unchanged restore") },
            persist = { error("No renderer settings are persisted by an unchanged restore") },
        ),
        system = SystemController(FakeSystemEnv(), FakeRootShell(), FakeDaemon(), sdkInt = 27),
        values = projection,
        applySetting = { _, _ -> error("No live settings are applied by an unchanged restore") },
        onEntityTargetChanged = { error("An unchanged restore cannot change the entity target") },
        setEntityLearningEnabled = { error("An unchanged restore cannot change learning mode") },
        effectiveDashboardIsBuiltin = { false },
        requestTameReconcileAfterCommit = { error("An unchanged restore cannot change package policy") },
        snapInvalidate = {},
        onReconfigure = {},
    )

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val DASHBOARD = "/office-panel"
        const val INSTANCE = "ha-boundary-instance"
        val IDS = listOf("light.office", "sensor.office")
    }
}
