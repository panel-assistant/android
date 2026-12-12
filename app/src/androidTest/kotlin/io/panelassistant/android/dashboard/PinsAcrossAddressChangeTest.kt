package io.panelassistant.android.dashboard

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.panelassistant.android.Config
import io.panelassistant.android.CoreInstrumentation
import io.panelassistant.android.adoptDashboardEntityInstance
import io.panelassistant.android.dashboardEntityInstanceKey
import io.panelassistant.android.dashboardEntityOverrides
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Invariant: a pin or exclusion edit never discards saved pins and exclusions it could not see. When Home
 * Assistant's address changes, the saved entries stay hidden until the panel identifies that instance again;
 * an edit made in between holds them aside, and identification returns them with the newer edits applied over
 * them. Another instance never sees them.
 *
 * The real manager and catalogue over this device's SQLite, through the entry points the Entities routes call;
 * the address change is the setter the configuration page uses, and identification is the adoption the
 * learner's discovery makes.
 */
@CoreInstrumentation
@RunWith(AndroidJUnit4::class)
class PinsAcrossAddressChangeTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val context = HistoricalCatalogFixture.isolatedContext(app, "pins-across-address-change")
    private val prefs = app.getSharedPreferences("pins-across-address-change-test", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Before fun clean() {
        HistoricalCatalogFixture.clean(context)
        prefs.edit().clear().commit()
    }

    @After fun tearDown() {
        scope.cancel()
        HistoricalCatalogFixture.clean(context)
        prefs.edit().clear().commit()
    }

    private fun stableKey(uuid: String) = EntityLearningProtocol.hash("ha-instance:$uuid")

    /** An identified panel, at [OLD_URL], with [saved] pins and exclusions. */
    private fun identifiedPanel(saved: String): Config {
        val stable = stableKey(UUID)
        prefs.edit()
            .putString("ha_url", OLD_URL)
            .putString("home_dashboard", "")
            .putString("dashboard_entity_instance", stable)
            .putString("dashboard_entity_instance_origin", OLD_URL)
            .putString("dashboard_entity_instance_uuid", UUID)
            .putString("dashboard_entity_dashboard_path", "/")
            .putBoolean("dashboard_entity_learning", true)
            .putString("dashboard_entity_overrides", saved)
            .putString("dashboard_entity_override_instance", "${stable.length}:$stable/")
            .commit()
        return Config(prefs)
    }

    private class Row(
        val name: String,
        val saved: String = SAVED,
        val moves: Boolean = true,
        /** The UUID discovery proves at the new address; null when it never does. */
        val identifiedAs: String? = UUID,
        val edit: (EntityLearningManager) -> Unit,
        val expected: Map<String, String>,
    )

    @Test fun anEditDuringAnAddressChangeKeepsTheSavedPinsAndExclusions() {
        val rows = listOf(
            Row("a pin", edit = { it.setOverride("sensor.new", "pinned", force = false) },
                expected = KEPT + ("sensor.new" to "pinned")),
            Row("a confirmed exclusion", edit = { it.setOverride("sensor.noisy", "forced_exclude", force = true) },
                expected = KEPT + ("sensor.noisy" to "forced_exclude")),
            Row("a pin of several", edit = { it.setOverrides(listOf("sensor.a", "sensor.b"), false, "pinned", false) },
                expected = KEPT + ("sensor.a" to "pinned") + ("sensor.b" to "pinned")),
            Row("a return to automatic", edit = { it.setOverride("sensor.unseen", "auto", force = false) },
                expected = KEPT),
            Row("an edit, then another", edit = {
                it.setOverride("sensor.first", "pinned", force = false)
                it.setOverride("light.kept", "forced_exclude", force = true)
            }, expected = KEPT + ("sensor.first" to "pinned") + ("light.kept" to "forced_exclude")),
            // Controls.
            Row("control: an edit with no address change", moves = false,
                edit = { it.setOverride("sensor.new", "pinned", force = false) },
                expected = KEPT + ("sensor.new" to "pinned")),
            Row("control: a first edit during the change", saved = "",
                edit = { it.setOverride("sensor.new", "pinned", force = false) },
                expected = mapOf("sensor.new" to "pinned")),
            Row("control: the new address is another Home Assistant", identifiedAs = OTHER_UUID,
                edit = { it.setOverride("sensor.new", "pinned", force = false) },
                expected = mapOf("sensor.new" to "pinned")),
            Row("control: the new address is never identified", identifiedAs = null,
                edit = { it.setOverride("sensor.new", "pinned", force = false) },
                expected = mapOf("sensor.new" to "pinned")),
        )
        val failures = mutableListOf<String>()
        for (row in rows) {
            clean()
            val config = identifiedPanel(row.saved)
            val manager = EntityLearningManager(context, config, scope, onFilterChanged = {})
            try {
                if (row.moves) {
                    // The same Home Assistant, now by name: its entries hide until the panel identifies it.
                    check(config.setHaConnection(NEW_URL, null))
                    manager.onTargetConfigurationChanged()
                }
                row.edit(manager)
                val legacyKey = EntityLearningProtocol.hash(EntityFilterProtocol.origin(NEW_URL))
                if (row.moves && row.identifiedAs != null) {
                    check(config.dashboardEntityInstanceKey == legacyKey) {
                        "${row.name}: the edit ran before identification (${config.dashboardEntityInstanceKey})"
                    }
                    check(config.adoptDashboardEntityInstance(NEW_URL, "/", row.identifiedAs, legacyKey, stableKey(row.identifiedAs)))
                }
                val effective = config.dashboardEntityOverrides
                if (effective != row.expected) failures += "${row.name}: ${row.expected} expected, $effective " +
                    "(raw ${prefs.getString("dashboard_entity_overrides", null)?.replace('\n', ' ')})"
            } finally {
                manager.close()
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    private companion object {
        const val OLD_URL = "http://192.168.1.10:8123"
        const val NEW_URL = "http://homeassistant.local:8123"
        const val UUID = "0f2b7c4a9d6e4b1f8a3c5e7d9b1a2c3d"
        const val OTHER_UUID = "9a8b7c6d5e4f40312a1b2c3d4e5f6071"
        const val SAVED = "+light.kept\n-light.gone"
        val KEPT = mapOf("light.kept" to "pinned", "light.gone" to "forced_exclude")
    }
}
