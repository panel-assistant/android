package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.fakePreferences
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The household Bluetooth proxy switch as `shared_settings.apply` records it on a panel. */
class BluetoothCentralTest {
    private val proxy = requireNotNull(SettingsRegistry.spec(BluetoothCentral.PROXY))

    private fun config(values: Map<String, Any?> = emptyMap(), bluetoothLe: Boolean? = true) =
        Config(fakePreferences(values).instance).also { config ->
            if (bluetoothLe != null) config.observedCapabilities = { Capabilities(hasBluetoothLe = bluetoothLe) }
        }

    private fun apply(config: Config, revision: Long, on: Any?): PanelAssistantManageReply {
        val settings = JSONObject().apply { if (on != null) put("bluetooth", JSONObject().put(BluetoothCentral.PROXY, on)) }
        val args = JSONObject().put("id", "rev").put("revision", revision).put("settings", settings)
        return PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(config), false) { true }
    }

    private fun own(config: Config) = BluetoothCentral.own(config.prefs)

    @Test fun `the first record covers a new panel and keeps an owner's choice that differs`() {
        data class Case(val stored: Boolean?, val household: Boolean, val own: Boolean, val planned: String?)
        for (case in listOf(
            // A panel added after the household switch went on takes it, though its default is off.
            Case(stored = null, household = true, own = false, planned = "true"),
            Case(stored = null, household = false, own = false, planned = null),
            // Nothing a panel does changes when it first follows: a stored choice that differs stays its own.
            Case(stored = false, household = true, own = true, planned = null),
            Case(stored = true, household = false, own = true, planned = null),
            Case(stored = true, household = true, own = false, planned = null),
        )) {
            val config = config(case.stored?.let { mapOf(BluetoothCentral.PROXY to it) }.orEmpty())
            assertEquals("$case", "applied", apply(config, 1, case.household).outcome)
            assertEquals("$case", if (case.own) setOf(BluetoothCentral.PROXY) else emptySet<String>(), own(config))
            assertEquals("$case", case.planned, BluetoothCentral.plan(config)[BluetoothCentral.PROXY])
        }
    }

    @Test fun `turning every panel on later takes a panel that was off and leaves one that was on`() {
        // Panel Assistant always sends Off first; a panel that agrees with All panels follows it, as in every group.
        val off = config(mapOf(BluetoothCentral.PROXY to false))
        val on = config(mapOf(BluetoothCentral.PROXY to true))
        for (config in listOf(off, on)) for ((revision, household) in listOf(1L to false, 2L to true)) apply(config, revision, household)
        assertEquals(mapOf(BluetoothCentral.PROXY to "true"), BluetoothCentral.plan(off))
        assertEquals(setOf(BluetoothCentral.PROXY), own(on))
    }

    @Test fun `a panel without a Bluetooth radio says so and is never switched on`() {
        val config = config(bluetoothLe = false)
        apply(config, 1, true)
        assertEquals(emptyMap<String, String>(), BluetoothCentral.plan(config))
        assertEquals(
            JSONArray(listOf(BluetoothCentral.PROXY)).toString(),
            BluetoothCentral.statusJson(config).getJSONArray("unavailable").toString(),
        )
    }

    @Test fun `a section that is not one on-off value refuses the whole apply`() {
        for (bad in listOf("true", 1, JSONObject.NULL)) {
            val config = config()
            assertEquals("$bad", PanelAssistantCommandProcessor.CODE_INVALID_VALUE, apply(config, 1, bad).code)
            assertFalse(BluetoothCentral.recorded(config.prefs))
        }
    }

    @Test fun `without the section the panel forgets the household value and keeps the setting it shows`() {
        val config = config()
        apply(config, 1, false)
        config.setRaw(proxy, "true")
        assertEquals(setOf(BluetoothCentral.PROXY), own(config))
        apply(config, 2, null)
        assertNull(BluetoothCentral.fleet(config.prefs))
        assertEquals(emptySet<String>(), own(config))
        assertTrue(config.bluetoothProxy)
    }
}
