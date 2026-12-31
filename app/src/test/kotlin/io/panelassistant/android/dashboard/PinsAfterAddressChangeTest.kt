package io.panelassistant.android.dashboard

import android.content.ContextWrapper
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.FakePreferences
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityInstanceKey
import io.panelassistant.android.dashboardEntityInstanceUuid
import io.panelassistant.android.dashboardEntityOverrides
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterManagement
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Invariant: after an address change, a Panel Assistant session accepted from the Home Assistant that owns the saved
 * pins identifies it again, whether or not mDNS answers: the pins apply and the session can serve the filter. At a new
 * address another Home Assistant never receives them, and a panel without hidden pins keeps its key and what it learned.
 * Excludes a different Home Assistant at an unchanged address, and builds whose filter is only central.
 */
class PinsAfterAddressChangeTest {
    @get:Rule val temporary = TemporaryFolder()

    @Before fun ordinaryBuild() = assumeFalse(BuildConfig.ENTITY_FILTER_CENTRAL_ONLY)

    @Test fun movingTheAddressAwayAndBackBringsThePinsBack() = onPanel { config, manager ->
        moveTo(config, "http://other.test:8123")
        moveTo(config, ORIGIN)
        assertHiddenThenIdentified(config, manager)
    }

    @Test fun aNewAddressForTheSameHomeAssistantKeepsThePins() = onPanel { config, manager ->
        config.setHaConnection("https://ha.example.test", "sample")
        assertHiddenThenIdentified(config, manager)
    }

    /** As found on a panel: a scan without mDNS had already saved a list without the pins under the address's own key. */
    @Test fun aPanelAlreadyStrandedRecoversAtItsNextSession() {
        val urlKey = EntityLearningProtocol.hash(ORIGIN)
        val target = dashboardEntityTargetKey(urlKey, HOME)
        onPanel(mapOf(
            "dashboard_entity_instance" to urlKey, "dashboard_entity_instance_uuid" to "",
            "dashboard_entity_filter_instance" to target, "dashboard_entity_applied_instance" to target,
        )) { config, manager ->
            assertHiddenThenIdentified(config, manager)
            assertEquals("the list stays in use until the scan replaces it", LIST, config.dashboardEntityFilterIds)
        }
    }

    /** The list was built without the pins, so identification rebuilds it: once, not at every session. */
    @Test fun identificationAsksForOneScan() = onPanel { config, manager ->
        // The JVM has no database: treat the catalogue as opened, and the scan as launched but never run.
        EntityLearningManager::class.java.getDeclaredField("initialized").apply { isAccessible = true }.set(manager, true)
        EntityLearningRuntime.attach(manager)
        hello(config, UUID)
        assertFalse("control: a panel that knows its instance needs none", manager.syncRunning())
        config.setHaConnection("https://ha.example.test", "sample")
        hello(config, UUID)
        assertTrue(manager.syncRunning())
    }

    @Test fun anotherHomeAssistantNeverReceivesThePins() = onPanel { config, manager ->
        config.setHaConnection("http://other.test:8123", "sample")
        EntityLearningRuntime.attach(manager)
        hello(config, OTHER)
        assertEquals("", config.dashboardEntityInstanceUuid)
        assertEquals(emptyMap<String, String>(), config.dashboardEntityOverrides)
        assertEquals("they stay with their own instance", "$PINS;$STABLE_TARGET", saved(config))
    }

    /** Never identified, so its evidence, rule decisions and visible pins are all recorded under the address's key. */
    @Test fun aPanelThatNeverKnewItsInstanceKeepsWhatItLearned() {
        val urlKey = EntityLearningProtocol.hash(ORIGIN)
        val target = dashboardEntityTargetKey(urlKey, HOME)
        onPanel(mapOf(
            "dashboard_entity_instance" to urlKey, "dashboard_entity_instance_uuid" to "",
            "dashboard_entity_filter_instance" to target, "dashboard_entity_applied_instance" to target,
            "dashboard_entity_override_instance" to target,
        )) { config, manager ->
            EntityLearningRuntime.attach(manager)
            hello(config, UUID)
            assertEquals(urlKey, config.dashboardEntityInstanceKey)
            assertEquals(mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude"), config.dashboardEntityOverrides)
        }
    }

    /** A scan's commit holds the learner's lock; the transport must not wait for it at every session. */
    @Test fun anIdentifiedPanelsSessionTakesNoLearnerLock() = onPanel { config, manager ->
        hello(config, UUID)
        var asked = false
        manager.adoptAcceptedInstance(UUID) { asked = true }
        assertFalse(asked)
    }

    @Test fun aSessionReplacedAfterItsBindingIdentifiesNothing() = onPanel { config, manager ->
        config.setHaConnection("https://ha.example.test", "sample")
        EntityLearningRuntime.attach(manager)
        var writes = 0
        hello(config, UUID) { write -> if (writes++ == 0) write() }
        assertTrue("the hello reached the identity step", writes > 1)
        assertEquals("", config.dashboardEntityInstanceUuid)
    }

    @Test fun anInstanceTheAddressNoLongerBelongsToIsNotTaken() = onPanel { config, manager ->
        config.setHaConnection("https://ha.example.test", "sample")
        hello(config, UUID)
        config.setHaConnection("http://other.test:8123", "sample")
        manager.adoptAcceptedInstance(UUID) { it() }
        assertEquals("", config.dashboardEntityInstanceUuid)
    }

    @Test fun aRefusedSaveLeavesTheSessionConnected() {
        val preferences = panel()
        onPanel(preferences) { config, manager ->
            config.setHaConnection("https://ha.example.test", "sample")
            hello(config, UUID)
            EntityLearningRuntime.attach(manager)
            var writes = 0
            hello(config, UUID) { write -> if (writes++ == 1) preferences.commitsSucceed.set(false); write() }
            assertEquals("", config.dashboardEntityInstanceUuid)
        }
    }

    private fun assertHiddenThenIdentified(config: Config, manager: EntityLearningManager) {
        val filters = PanelAssistantEntityFilterManagement(config, manager)
        val before = hello(config, UUID)
        assertEquals("control: hidden while unidentified", emptyMap<String, String>(), config.dashboardEntityOverrides)
        assertNull("control: no filter can be served", filters.captureSession(before))
        EntityLearningRuntime.attach(manager)
        val accepted = hello(config, UUID)
        assertEquals(UUID, config.dashboardEntityInstanceUuid)
        assertEquals(STABLE, config.dashboardEntityInstanceKey)
        assertEquals(mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude"), config.dashboardEntityOverrides)
        assertNotNull("the same session can serve the filter", filters.captureSession(accepted))
    }

    /** The service address save, then the learner choosing the new address's own key. */
    private fun moveTo(config: Config, url: String) {
        config.setHaConnection(url, "sample")
        val key = EntityLearningProtocol.hash(url)
        assertEquals(key, config.prepareDashboardEntityInstance(url, HOME, key))
    }

    /** The service's own binding of an accepted session; it reaches the learner once that is attached. */
    private fun hello(config: Config, uuid: String, whileCurrent: (() -> Unit) -> Unit = { it() }): PanelAssistantSession {
        val session = PanelAssistantSession(
            5, "session", listOf("management", "entity_filter"), "1.1.0",
            connection = HaConnectionAdvertisement(uuid, "b".repeat(32), emptyList()), entryId = "entry",
        )
        assertTrue(bindAcceptedHello(config, HaConnectionRoutes.current(config), session, whileCurrent = whileCurrent) { emptyList() })
        return session
    }

    private fun saved(config: Config) =
        config.prefs.getString("dashboard_entity_overrides", "") + ";" + config.prefs.getString("dashboard_entity_override_instance", "")

    private fun panel(changes: Map<String, Any> = emptyMap()) = fakePreferences(mapOf(
        "panel_id" to "address-change", "friendly_name" to "Address change",
        "ha_url" to ORIGIN, "ha_token" to "sample", "home_dashboard" to HOME,
        "dashboard_entity_instance" to STABLE, "dashboard_entity_instance_uuid" to UUID,
        "dashboard_entity_instance_origin" to ORIGIN, "dashboard_entity_dashboard_path" to HOME,
        "dashboard_entity_filter_instance" to STABLE_TARGET, "dashboard_entity_applied_instance" to STABLE_TARGET,
        "dashboard_entity_filter_enabled" to true, "dashboard_entity_filter_ids" to LIST.joinToString("\n"),
        "dashboard_entity_learning" to true, "dashboard_entity_learning_applied" to true,
        "dashboard_entity_overrides" to PINS, "dashboard_entity_override_instance" to STABLE_TARGET,
    ) + changes)

    private fun onPanel(changes: Map<String, Any> = emptyMap(), test: (Config, EntityLearningManager) -> Unit) = onPanel(panel(changes), test)

    private fun onPanel(preferences: FakePreferences, test: (Config, EntityLearningManager) -> Unit) = runTest {
        val directory = temporary.newFolder()
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = directory
            override fun getNoBackupFilesDir(): File = directory
            override fun getDatabasePath(name: String): File = File(directory, name)
            override fun getApplicationContext() = this
        }
        val config = Config(preferences.instance)
        val manager = EntityLearningManager(context, config, backgroundScope, onFilterChanged = {})
        try { test(config, manager) } finally { EntityLearningRuntime.detach(manager); manager.close() }
    }

    private companion object {
        const val ORIGIN = "http://ha.test:8123"
        const val HOME = "/test-floor"
        const val PINS = "+light.kept\n-light.gone"
        val UUID = "a".repeat(32)
        val OTHER = "c".repeat(32)
        val STABLE = EntityLearningProtocol.hash("ha-instance:$UUID")
        val STABLE_TARGET = dashboardEntityTargetKey(STABLE, HOME)
        val LIST = listOf("light.listed", "sensor.listed")
    }
}
