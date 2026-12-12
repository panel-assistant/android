package io.panelassistant.android

import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityLearningProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The writers of the saved pins and exclusions other than an owner's edit (whose rows run on a device against
 * the real catalogue in PinsAcrossAddressChangeTest), between an address change and identification of the
 * same Home Assistant.
 */
class HeldEntityOverridesTest {
    private val stable = EntityLearningProtocol.hash("ha-instance:$UUID")
    private val legacy = EntityLearningProtocol.hash(EntityFilterProtocol.origin(NEW_URL))

    private fun movedPanel(): Config {
        val config = Config(fakePreferences(mapOf(
            "ha_url" to OLD_URL,
            "home_dashboard" to "",
            "dashboard_entity_instance" to stable,
            "dashboard_entity_instance_origin" to OLD_URL,
            "dashboard_entity_instance_uuid" to UUID,
            "dashboard_entity_dashboard_path" to "/",
            "dashboard_entity_learning" to true,
            "dashboard_entity_overrides" to "+light.kept\n-light.gone",
            "dashboard_entity_override_instance" to dashboardEntityTargetKey(stable, "/"),
        )).instance)
        assertTrue(config.setHaConnection(NEW_URL, null))
        assertEquals(legacy, config.prepareDashboardEntityInstance(EntityFilterProtocol.origin(NEW_URL), "/", legacy))
        assertEquals("the saved entries are hidden until identification", emptyMap<String, String>(), config.dashboardEntityOverrides)
        return config
    }

    private fun identify(config: Config) =
        assertTrue(config.adoptDashboardEntityInstance(NEW_URL, "/", UUID, legacy, stable))

    @Test fun anEvidenceResetBeforeIdentificationKeepsTheEntriesItCouldNotSee() {
        val config = movedPanel()
        assertTrue(config.commitDashboardEntityEvidenceReset(clearFilter = true))
        identify(config)
        assertEquals(KEPT, config.dashboardEntityOverrides)
    }

    @Test fun aRestoreBeforeIdentificationReplacesWhatAnEarlierEditHeld() {
        val config = movedPanel()
        assertTrue(config.setDashboardEntityOverrides(mapOf("sensor.new" to "pinned")))
        val restored = config.dashboardEntityBackupState().copy(
            overrides = "+sensor.restored",
            overrideOwner = dashboardEntityTargetKey(legacy, "/"),
        )
        val editor = config.editor()
        config.stageDashboardEntityBackupState(editor, restored)
        assertTrue(editor.commit())
        identify(config)
        assertEquals(mapOf("sensor.restored" to "pinned"), config.dashboardEntityOverrides)
    }

    @Test fun anEditBeforeIdentificationReturnsTheEntriesUnderTheEdit() {
        val config = movedPanel()
        assertTrue(config.setDashboardEntityOverrides(mapOf("light.gone" to "pinned", "sensor.new" to "pinned")))
        identify(config)
        assertEquals(mapOf("light.kept" to "pinned", "light.gone" to "pinned", "sensor.new" to "pinned"), config.dashboardEntityOverrides)
    }

    private companion object {
        const val OLD_URL = "http://192.168.1.10:8123"
        const val NEW_URL = "http://homeassistant.local:8123"
        const val UUID = "0f2b7c4a9d6e4b1f8a3c5e7d9b1a2c3d"
        val KEPT = mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude")
    }
}
