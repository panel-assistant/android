package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol
import org.json.JSONObject
import io.panelassistant.android.panelassistant.PanelAssistantSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LegacyAutoStartupHoldTest {
    private val origin = "http://192.0.2.16:8123"
    private val path = "/retained-dashboard"
    private val uu = "1".repeat(32)
    private val ad = HaConnectionAdvertisement(uu, "2".repeat(32), emptyList())
    private val accepted = PanelAssistantSession(
        protocol = 5, token = "current", integrationVersion = "1.1.0", connection = ad,
        entryId = "01J00000000000000000000CCC", capabilities = emptyList(),
    )
    private val legacy = EntityLearningProtocol.hash(origin)
    private val stable = EntityLearningProtocol.hash("ha-instance:$uu")
    private val ids = "sensor.one\nsensor.two"

    private fun fixture(prior: Boolean = true): FakePreferences {
        val prefs = fakePreferences(mapOf(
            "ha_url" to origin, "ha_token" to "account", "home_dashboard" to "",
            "dashboard_entity_learning" to true, "dashboard_entity_learning_applied" to true,
            "dashboard_entity_filter_enabled" to true, "dashboard_entity_auto_static" to false, "dashboard_entity_auto_runtime" to true,
            "dashboard_entity_instance" to legacy, "dashboard_entity_instance_origin" to origin,
            "dashboard_entity_dashboard_path" to path, "dashboard_entity_filter_ids" to ids,
            "dashboard_entity_filter_instance" to dashboardEntityTargetKey(legacy, path),
            "dashboard_entity_applied_instance" to dashboardEntityTargetKey(legacy, path),
            "dashboard_entity_override_instance" to dashboardEntityTargetKey(stable, "/"), "dashboard_entity_overrides" to "+sensor.one",
        ))
        if (prior) {
            val config = Config(prefs.instance)
            assertTrue(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config), ad, accepted.entryId))
        }
        return prefs
    }

    private fun Config.arm(granted: Boolean = false): Boolean = armLegacyAutoHold(forceGranted = granted) { old, new, dashboard, record, selected ->
        old == legacy && new == stable && dashboard == path && record == haConnectionRecord() && selected == ids
    }

    @Test fun holdSurvivesRestartAndNamespaceAdoptionWithoutEditingSelection() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        val before = config.dashboardEntityBackupState()
        assertTrue(config.arm())
        assertEquals(before, config.dashboardEntityBackupState())
        assertTrue(Config(prefs.instance).hasLegacyAutoHold())
        assertTrue(config.adoptDashboardEntityInstance(origin, path, uu, legacy, stable))
        assertTrue(config.hasLegacyAutoHold())
        val reopened = Config(prefs.instance)
        assertTrue(reopened.hasLegacyAutoHold())
        assertTrue(reopened.armLegacyAutoHold { _, _, _, _, _ -> error("existing hold must not run SQL") })
        assertEquals(ids, reopened.dashboardEntityBackupState().filterIds)
        assertEquals("", reopened.homeDashboard)
    }

    @Test fun acceptedUnsupportedBeforeOrAfterStartupResumesAndDoesNotRearmUntilGranted() {
        for (arrivalBeforeStartup in listOf(true, false)) {
            val prefs = fixture()
            val config = Config(prefs.instance)
            if (!arrivalBeforeStartup) assertTrue(config.arm())
            assertEquals(!arrivalBeforeStartup, config.releaseUnsupportedLegacyAutoHold(HaConnectionRoutes.current(config), accepted))
            assertFalse(config.releaseUnsupportedLegacyAutoHold(HaConnectionRoutes.current(config), accepted))
            val restarted = Config(prefs.instance)
            assertFalse(restarted.hasLegacyAutoHold())
            assertFalse(restarted.armLegacyAutoHold { _, _, _, _, _ -> error("released custody must not rearm on restart") })
            assertTrue(restarted.arm(granted = true))
            assertTrue(restarted.hasLegacyAutoHold())
        }
    }

    @Test fun renewedGrantRearmsOnlyTheReleasedAdoptedBaselineWithItsOriginalRecovery() {
        for (intact in listOf(true, false)) {
            val prefs = fixture()
            val config = Config(prefs.instance)
            assertTrue(config.arm())
            assertTrue(config.adoptDashboardEntityInstance(origin, path, uu, legacy, stable))
            val route = HaConnectionRoutes.current(config)
            assertTrue(config.releaseUnsupportedLegacyAutoHold(route, accepted))
            if (!intact) prefs.values.remove(LEGACY_AUTO_RECOVERY_KEY)
            val before = config.dashboardEntityBackupState()
            val granted = accepted.copy(capabilities = listOf("entity_filter"))
            val verified = kotlinx.coroutines.runBlocking {
                bindLegacyAutoIdentity(config, route, granted, { it() }, { _, _ ->
                    EntityLearningProtocol.HomeDashboardResolution(path, EntityLearningProtocol.HomeDashboardSource.USER_DEFAULT)
                }, { _, _, _, _, _ -> error("stable custody uses the original receipt") })
            }
            assertEquals(intact, verified)
            assertEquals(intact, config.hasLegacyAutoHold())
            assertEquals(before, config.dashboardEntityBackupState())
        }
    }

    @Test fun aDifferentAccountEntryRouteOrPolicyCannotControlTheHold() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        assertTrue(config.arm())
        val route = HaConnectionRoutes.current(config)
        for (session in listOf(accepted.copy(capabilities = listOf("entity_filter")), accepted.copy(entryId = "other"),
            accepted.copy(connection = ad.copy(userId = "3".repeat(32))), accepted.copy(connection = null))) {
            assertFalse(config.releaseUnsupportedLegacyAutoHold(route, session))
            assertTrue(config.hasLegacyAutoHold())
        }
        for ((key, value) in mapOf(
            "dashboard_entity_auto_runtime" to false, "dashboard_entity_filter_ids" to "sensor.unrelated",
            "home_dashboard" to "/new", "ha_token" to "new-account",
        )) {
            val saved = prefs.values[key]
            prefs.values[key] = value
            assertFalse(key, config.hasLegacyAutoHold())
            prefs.values[key] = saved
            assertTrue(key, config.hasLegacyAutoHold())
        }
        prefs.values[HaConnectionRoutes.EPOCH_KEY] = config.haRouteEpoch() + 1
        assertFalse(config.releaseUnsupportedLegacyAutoHold(route, accepted))
    }

    @Test fun noRowProofNoPriorAccountOrFailedCommitLeavesAnUnarmedPanelUntouched() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        val before = config.dashboardEntityBackupState()
        assertFalse(config.armLegacyAutoHold { _, _, _, _, _ -> false })
        assertNull(prefs.values[LEGACY_AUTO_HOLD_KEY])
        prefs.commitsSucceed.set(false)
        assertFalse(config.arm())
        assertFalse(config.releaseUnsupportedLegacyAutoHold(HaConnectionRoutes.current(config), accepted))
        assertNull(prefs.values[LEGACY_AUTO_HOLD_KEY])
        assertEquals(before, config.dashboardEntityBackupState())
        val unknown = Config(fixture(prior = false).instance)
        assertFalse(unknown.arm())
        assertFalse(unknown.releaseUnsupportedLegacyAutoHold(HaConnectionRoutes.current(unknown), accepted))
        assertNull(unknown.prefs.getString(LEGACY_AUTO_HOLD_KEY, null))
    }
    @Test fun timeoutReleasesOnlyTheCurrentHoldAndRetainsEvidenceForTheOperator() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        assertTrue(config.arm())
        val token = requireNotNull(config.activeLegacyAutoHoldToken())
        val recovery = requireNotNull(prefs.values[LEGACY_AUTO_RECOVERY_KEY] as? String)
        assertEquals(ids, JSONObject(recovery).getString("filter_ids"))
        assertEquals(dashboardEntityTargetKey(stable, "/"), JSONObject(recovery).getString("override_owner"))
        assertEquals(JSONObject(recovery).getString("digest"), token.substringBefore(':'))
        assertFalse(config.abandonLegacyAutoHold("wrong"))
        assertTrue(config.hasLegacyAutoHold())
        assertTrue(Config(prefs.instance).abandonLegacyAutoHold(token))
        assertFalse(config.hasLegacyAutoHold())
        assertFalse(config.abandonLegacyAutoHold(token))
        assertEquals(recovery, prefs.values[LEGACY_AUTO_RECOVERY_KEY])
        assertTrue(config.arm(granted = true))
        assertFalse(config.abandonLegacyAutoHold(token))
        assertTrue(config.hasLegacyAutoHold())
        assertTrue(config.abandonLegacyAutoHold(requireNotNull(config.activeLegacyAutoHoldToken())))
        prefs.values[LEGACY_AUTO_RECOVERY_KEY] = "unrelated preserved evidence"
        assertFalse(config.arm(granted = true))
        assertEquals("unrelated preserved evidence", prefs.values[LEGACY_AUTO_RECOVERY_KEY])
    }

    @Test fun actualCompatibilityLocalWriterResumesOnlyAfterAcceptedUnsupported() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        val before = config.dashboardEntityBackupState()
        assertTrue(config.arm())
        assertFalse(config.commitDashboardEntitySubscription(true, listOf("sensor.replacement"), applied = true))
        assertOriginalState(prefs, before)
        assertTrue(config.releaseUnsupportedLegacyAutoHold(HaConnectionRoutes.current(config), accepted))
        assertTrue(config.commitDashboardEntitySubscription(true, listOf("sensor.replacement"), applied = true))
        assertEquals("sensor.replacement", Config(prefs.instance).dashboardEntityBackupState().filterIds)
        assertEquals(ids, JSONObject(prefs.values[LEGACY_AUTO_RECOVERY_KEY] as String).getString("filter_ids"))
    }

    @Test fun actualConfirmedServedCommitRetiresHoldAndRecoveryEvidenceTogether() {
        val prefs = fixture()
        val config = Config(prefs.instance)
        assertTrue(config.arm())
        assertTrue(config.adoptDashboardEntityInstance(origin, path, uu, legacy, stable))
        val wanted = ids.lines()
        assertEquals(ServedEntityFilterStatus.APPLIED,
            config.commitServedEntityFilter(stable, wanted, EntityFilterProtocol.hash(wanted), expectedOrigin = origin).status)
        val reopened = Config(prefs.instance)
        assertTrue(reopened.dashboardEntityServerManaged)
        assertFalse(reopened.hasLegacyAutoHold())
        assertNull(prefs.values[LEGACY_AUTO_HOLD_KEY])
        assertNull(prefs.values[LEGACY_AUTO_RECOVERY_KEY])
    }

    private fun assertOriginalState(prefs: FakePreferences, before: DashboardEntityBackupState) =
        assertEquals(before, Config(prefs.instance).dashboardEntityBackupState())

}
