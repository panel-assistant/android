package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import io.panelassistant.android.panelassistant.PanelAssistantSession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyAutoFilterIdentityTest {
    private val origin = "http://192.0.2.16:8123"
    private val dashboard = "/saved-dashboard"
    private val uuid = "1".repeat(32)
    private val advertisement = HaConnectionAdvertisement(uuid, "2".repeat(32), emptyList())
    private val entry = "01J00000000000000000000CCC"
    private val accepted = PanelAssistantSession(
        protocol = 5, token = "session", capabilities = listOf("entity_filter"), integrationVersion = "1.1.0",
        connection = advertisement, entryId = entry,
    )
    private val legacy = EntityLearningProtocol.hash(origin)
    private val stable = EntityLearningProtocol.hash("ha-instance:$uuid")
    private val ids = (1..16).map { "sensor.retained_" + it.toString().padStart(2, '0') }.joinToString("\n")

    private class Panel(val prefs: FakePreferences, val config: Config, val route: HaConnectionRoute)

    private fun panel(priorHello: Boolean = true, extra: Map<String, Any> = emptyMap()): Panel {
        val prefs = fakePreferences(mapOf(
            "ha_url" to origin, "ha_token" to "fixture", "home_dashboard" to "",
            "dashboard_entity_learning" to true, "dashboard_entity_learning_applied" to true,
            "dashboard_entity_filter_enabled" to true, "dashboard_entity_auto_static" to false,
            "dashboard_entity_auto_runtime" to true, "dashboard_entity_filter_ids" to ids,
            "dashboard_entity_instance" to legacy, "dashboard_entity_instance_origin" to origin,
            "dashboard_entity_dashboard_path" to dashboard, "dashboard_entity_instance_uuid" to "",
            "dashboard_entity_filter_instance" to dashboardEntityTargetKey(legacy, dashboard),
            "dashboard_entity_applied_instance" to dashboardEntityTargetKey(legacy, dashboard),
            "dashboard_entity_override_instance" to dashboardEntityTargetKey(stable, "/"),
            "dashboard_entity_overrides" to "+sensor.retained_01",
        ) + extra)
        val config = Config(prefs.instance)
        if (priorHello) assertTrue(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), advertisement, entry))
        return Panel(prefs, config, HaConnectionRoutes.current(config))
    }

    private fun bind(
        panel: Panel,
        session: PanelAssistantSession = accepted,
        current: ((() -> Unit) -> Unit) = { it() },
        home: suspend (String, () -> Boolean) -> HomeDashboardResolution? = { _, _ ->
            HomeDashboardResolution(dashboard, HomeDashboardSource.USER_DEFAULT)
        },
        rows: (String, String, String, String, String) -> Boolean = { old, new, path, record, filter ->
            old == legacy && new == stable && path == dashboard && record == panel.config.haConnectionRecord() && filter == ids
        },
    ): Boolean = runBlocking { bindLegacyAutoIdentity(panel.config, panel.route, session, current, home, rows) }

    private fun assertOriginal(panel: Panel, original: DashboardEntityBackupState) =
        assertEquals(original, Config(panel.prefs.instance).dashboardEntityBackupState())

    @Test fun storedLegacySelectionAndAlreadyStablePinSurviveFreshAccountHomeAndCurrentHello() {
        for (source in listOf(HomeDashboardSource.USER_DEFAULT, HomeDashboardSource.SYSTEM_DEFAULT, HomeDashboardSource.FIRST_LEGAL)) {
            val panel = panel()
            val before = panel.config.dashboardEntityBackupState()
            var verifiedUserHome = false
            var matchedRows = false
            assertTrue(bind(panel, home = { requested, current ->
                assertEquals("", requested)
                assertTrue(current())
                verifiedUserHome = true
                HomeDashboardResolution(dashboard, source)
            }, rows = { old, new, path, record, selected ->
                assertEquals(listOf(legacy, stable, dashboard, panel.config.haConnectionRecord(), ids),
                    listOf(old, new, path, record, selected))
                matchedRows = true
                true
            }))
            val after = Config(panel.prefs.instance)
            val owner = dashboardEntityTargetKey(stable, dashboard)
            assertEquals(before.copy(instanceKey = stable, instanceUuid = uuid, filterOwner = owner, appliedOwner = owner),
                after.dashboardEntityBackupState())
            assertEquals("", after.homeDashboard)
            assertFalse(after.dashboardEntityAutoStatic)
            assertTrue(after.dashboardEntityAutoRuntime)
            assertFalse(after.dashboardEntityServerManaged)
            assertTrue(verifiedUserHome && matchedRows)
        }
    }

    @Test fun freshGrantCannotTransferOldSelectionWithoutIndependentlyBoundAccount() {
        val other = "3".repeat(32)
        for ((panel, hello) in listOf(
            panel(priorHello = false) to accepted,
            panel() to accepted.copy(connection = advertisement.copy(instanceId = other)),
            panel() to accepted.copy(connection = advertisement.copy(userId = other)),
            panel() to accepted.copy(entryId = "01J00000000000000000000DDD"),
            panel() to accepted.copy(capabilities = emptyList()),
            panel() to accepted.copy(connection = null),
        )) {
            val before = panel.config.dashboardEntityBackupState()
            assertFalse(bind(panel, session = hello))
            assertOriginal(panel, before)
        }
    }

    @Test fun waitingForActualHomeDoesNotAuthorizeWrongRouteOrAnUnobservedDefault() {
        for (resolution in listOf(null,
            HomeDashboardResolution(dashboard, HomeDashboardSource.CACHED),
            HomeDashboardResolution(dashboard, HomeDashboardSource.NONE),
            HomeDashboardResolution("/different-home", HomeDashboardSource.USER_DEFAULT),
        )) {
            val panel = panel()
            val before = panel.config.dashboardEntityBackupState()
            assertFalse(bind(panel, home = { _, _ -> resolution }))
            assertOriginal(panel, before)
        }
        for (change in listOf("home_dashboard", "ha_token", HaConnectionRoutes.EPOCH_KEY, "dashboard_entity_auto_static")) {
            val panel = panel()
            val before = panel.config.dashboardEntityBackupState()
            assertFalse(bind(panel, home = { _, _ ->
                panel.prefs.values[change] = when (change) {
                    HaConnectionRoutes.EPOCH_KEY -> panel.config.haRouteEpoch() + 1
                    "dashboard_entity_auto_static" -> true
                    else -> "different"
                }
                HomeDashboardResolution(dashboard, HomeDashboardSource.USER_DEFAULT)
            }))
            assertOriginal(panel, before)
        }
    }

    @Test fun revokedSessionFailedRowProofAndForeignManualOwnerCannotBeAdopted() {
        val panel = panel()
        val before = panel.config.dashboardEntityBackupState()
        assertFalse(bind(panel, current = { _ -> }))
        assertOriginal(panel, before)
        assertFalse(bind(panel, rows = { _, _, _, _, _ -> false }))
        assertOriginal(panel, before)
        val foreign = panel(extra = mapOf("dashboard_entity_override_instance" to dashboardEntityTargetKey("foreign", dashboard)))
        val foreignBefore = foreign.config.dashboardEntityBackupState()
        assertFalse(bind(foreign))
        assertOriginal(foreign, foreignBefore)
    }

    @Test fun wrongFilterOwnerAndFailedDurableCommitKeepOriginalSelectionAndPin() {
        val wrong = panel(extra = mapOf("dashboard_entity_filter_instance" to dashboardEntityTargetKey(legacy, "/other")))
        val beforeWrong = wrong.config.dashboardEntityBackupState()
        assertFalse(bind(wrong))
        assertOriginal(wrong, beforeWrong)

        val failed = panel()
        val beforeFailed = failed.config.dashboardEntityBackupState()
        failed.prefs.commitsSucceed.set(false)
        assertFalse(bind(failed))
        assertOriginal(failed, beforeFailed)
    }
}
