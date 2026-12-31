package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.forgetHaRoutes
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Central System settings, through the entry points Panel Assistant and the panel's own writers use:
 * `shared_settings.apply`, the registry's own writes, the managed `system_own_clear`, the hello and the status block.
 * The same group definition serves the Built-in renderer card ([RendererCentralTest]).
 */
class SystemCentralTest {
    private val language = requireNotNull(SettingsRegistry.spec(SystemCentral.UI_LANGUAGE))
    private val notifications = requireNotNull(SettingsRegistry.spec(SystemCentral.NOTIFICATIONS))
    private val keepOff = requireNotNull(SettingsRegistry.spec(SystemCentral.ADB_KEEP_OFF))

    /** A panel whose server observed it can control ADB, unless [networkAdb] says otherwise or is null (not yet seen). */
    private fun config(values: Map<String, Any?> = emptyMap(), networkAdb: Boolean? = true) =
        Config(fakePreferences(values).instance).also { config ->
            if (networkAdb != null) config.observedCapabilities = { Capabilities(networkAdb = networkAdb) }
        }

    /** Defaults match the registry defaults, so a test names only the values that differ. */
    private fun system(language: Any = "auto", notifications: Any = false, warning: Any = true, keepOff: Any = false) = JSONObject()
        .put(SystemCentral.UI_LANGUAGE, language).put(SystemCentral.NOTIFICATIONS, notifications)
        .put(SystemCentral.NETWORK_WARNING, warning).put(SystemCentral.ADB_KEEP_OFF, keepOff)

    private fun renderer() = JSONObject().put(RendererCentral.THEME, "Light").put(RendererCentral.IDLE_RETURN, 0)
        .put(RendererCentral.FULLSCREEN, true).put(RendererCentral.NATIVE_KIOSK, false)

    private fun apply(config: Config, revision: Long, system: JSONObject?, renderer: JSONObject? = null): PanelAssistantManageReply {
        val settings = JSONObject().apply {
            system?.let { put("system", it) }
            renderer?.let { put("renderer", it) }
        }
        val args = JSONObject().put("id", "rev").put("revision", revision).put("settings", settings)
        return PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(config), false) { true }
    }

    private fun own(config: Config) = SystemCentral.own(config.prefs)

    @Test fun `a first fleet record keeps every differing value as this panel's own and changes no value`() {
        val config = config()
        config.setRaw(language, "de")
        config.setRaw(notifications, "true")
        config.setRaw(keepOff, "true")
        assertEquals("applied", apply(config, 1, system()).outcome)

        assertEquals(setOf(SystemCentral.UI_LANGUAGE, SystemCentral.NOTIFICATIONS, SystemCentral.ADB_KEEP_OFF), own(config))
        assertEquals("de", config.getRaw(language))
        assertEquals("true", config.getRaw(notifications))
        assertEquals("true", config.getRaw(keepOff))
        assertEquals(emptyMap<String, String>(), SystemCentral.plan(config))
    }

    @Test fun `a system section of the wrong shape refuses the whole apply and records nothing`() {
        val bad = listOf(
            system().apply { remove(SystemCentral.ADB_KEEP_OFF) },
            system(language = "xx"),
            system(language = 1),
            system(notifications = "true"),
            system(warning = 1),
            system(keepOff = "false"),
            JSONArray(),
        )
        for (section in bad) {
            val config = config()
            val settings = JSONObject().put("system", section)
            val args = JSONObject().put("id", "rev").put("revision", 1).put("settings", settings)
            val reply = PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(config), false) { true }
            assertEquals(section.toString(), PanelAssistantCommandProcessor.CODE_INVALID_VALUE, reply.code)
            assertFalse(SystemCentral.recorded(config.prefs))
            assertFalse(RendererCentral.recorded(config.prefs))
        }
        assertEquals("applied", apply(config(), 1, system(language = "de")).outcome)
    }

    @Test fun `a system section naming any other key is refused whole, the REST API included`() {
        for (extra in listOf("rest_api", "network_adb", "cpu_governor")) {
            val config = config()
            assertEquals(extra, PanelAssistantCommandProcessor.CODE_INVALID_VALUE, apply(config, 1, system().put(extra, true)).code)
            assertFalse(SystemCentral.recorded(config.prefs))
            assertEquals("false", config.getRaw(requireNotNull(SettingsRegistry.spec("rest_api"))))
        }
        assertNull(CentralGroup.of("rest_api"))
        assertNull(CentralGroup.of("network_adb"))
        // The renderer section keeps ignoring a key it does not know, as before.
        assertEquals("applied", apply(config(), 1, null, renderer().put("dashboard_zoom", 100)).outcome)
    }

    @Test fun `a revision recorded by a build that read renderer but not system is offered as none`() {
        // The renderer build recorded revision 4 with its renderer section and left no system marker.
        val config = config(mapOf(
            "device_local_shared_settings_id" to "rev", "device_local_shared_settings_revision" to 4L,
            "device_local_shared_settings_gestures" to "{}", RendererCentral.FLEET_PREF to "",
        ))
        val store = PanelAssistantSharedSettingsStore.of(config)
        assertNull(store.applied())
        assertEquals(0, PanelAssistantSharedSettings.offer(store).length())
        apply(config, 4, system())
        assertEquals(4L, store.applied()?.revision)
        // A record that carried no system section still counts as read.
        apply(config, 5, null)
        assertEquals(5L, store.applied()?.revision)
    }

    @Test fun `each group keeps its own record and an apply without a section drops only that group's`() {
        val config = config()
        config.setRaw(language, "de")
        apply(config, 1, system(), renderer())
        assertNotNull(RendererCentral.fleet(config.prefs))
        assertEquals(setOf(SystemCentral.UI_LANGUAGE), own(config))
        apply(config, 2, null, renderer())
        assertEquals("", config.prefs.getString(SystemCentral.FLEET_PREF, null))
        assertEquals(emptySet<String>(), own(config))
        assertNotNull(RendererCentral.fleet(config.prefs))
        assertEquals("de", config.getRaw(language))
        // With no fleet, a local change marks nothing.
        config.setRaw(language, "fr")
        assertEquals(emptySet<String>(), own(config))
        assertTrue(SystemCentral.statusJson(config).isNull("fleet"))
        apply(config, 3, system(), null)
        assertNull(RendererCentral.fleet(config.prefs))
        assertNotNull(SystemCentral.fleet(config.prefs))
    }

    @Test fun `Keep ADB off is offered and reconciled on the panel's real capabilities, but kept whatever they read`() {
        // The server observed a panel with no way to control ADB (perhaps root was not reachable yet).
        val config = config(networkAdb = false)
        assertFalse(SystemCentral.available(config, SystemCentral.ADB_KEEP_OFF))
        config.setRaw(keepOff, "true")
        apply(config, 1, system())
        // The owner's lock-down is this panel's own: a capability that reads true later never undoes it.
        assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(config))
        assertEquals(emptyMap<String, String>(), SystemCentral.plan(config, Capabilities(networkAdb = true)))
        apply(config, 2, system(keepOff = true, language = "de"))
        config.setRaw(keepOff, "false")
        // Following again needs a Reset; a following key is reconciled only where the panel offers it.
        assertTrue(config.synchronizedTransaction { SystemCentral.clearOwn(config, SystemCentral.ADB_KEEP_OFF) })
        assertEquals(mapOf(SystemCentral.UI_LANGUAGE to "de"), SystemCentral.plan(config))
        assertEquals(listOf(SystemCentral.ADB_KEEP_OFF),
            SystemCentral.statusJson(config).getJSONArray("unavailable").let { a -> (0 until a.length()).map(a::getString) })
        // Capabilities a caller holds decide over the last observation: the server's reconcile passes its own.
        assertEquals(mapOf(SystemCentral.UI_LANGUAGE to "de", SystemCentral.ADB_KEEP_OFF to "true"),
            SystemCentral.plan(config, Capabilities(networkAdb = true)))
        assertEquals(0, SystemCentral.statusJson(config, Capabilities(networkAdb = true)).getJSONArray("unavailable").length())
    }

    @Test fun `before the panel is observed a local Keep ADB off write still keeps its value as own`() {
        val config = config(networkAdb = null)
        assertTrue(config.setAdbKeepOff(false))
        apply(config, 1, system(keepOff = true))
        // The stored Off differs from All panels On and the capability is not known to be missing.
        assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(config))
        // Nothing is planned on a guess: reconcile passes the capabilities it observed.
        assertEquals(emptyMap<String, String>(), SystemCentral.plan(config, Capabilities(networkAdb = false)))
    }

    /** The Network ADB exclusion and its reverts write through Config.stage, so they keep the own set. */
    @Test fun `the Network ADB exclusion write makes Off this panel's own and its revert follows All panels again`() {
        val config = config()
        apply(config, 1, system(keepOff = true))
        config.setRaw(keepOff, "true")
        assertEquals(emptySet<String>(), own(config))
        val wasOwn = config.adbKeepOffOwn
        assertTrue(config.setAdbKeepOff(false))
        assertEquals(setOf(SystemCentral.ADB_KEEP_OFF), own(config))
        // A refused give-back puts Keep ADB off back on: the panel follows All panels again, as before.
        assertTrue(config.revertAdbKeepOff(true, wasOwn))
        assertEquals("true", config.getRaw(keepOff))
        assertEquals(emptySet<String>(), own(config))
    }

    /** All panels says Off while the panel, still following, has not yet taken it: an undone Off leaves it following. */
    @Test fun `an undone write of the All panels value leaves the panel following All panels`() {
        val config = config()
        config.setRaw(keepOff, "true")
        apply(config, 1, system(keepOff = true))
        apply(config, 2, system(keepOff = false))
        assertEquals(emptySet<String>(), own(config))
        val wasOwn = config.adbKeepOffOwn
        assertTrue(config.setAdbKeepOff(false))
        assertTrue(config.revertAdbKeepOff(true, wasOwn))
        assertEquals("true", config.getRaw(keepOff))
        assertEquals(emptySet<String>(), own(config))
    }

    @Test fun `system_own_clear must be the only key and name a central System setting`() = runBlocking {
        val cleared = mutableListOf<String>()
        suspend fun send(settings: Map<String, String>) = PanelAssistantManagedSettings.apply(
            settings, admit = { true }, validate = { it }, commit = { _, _ -> true },
            clearRendererOwn = { key, _ -> cleared += key; null },
        )
        assertNull(send(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.ADB_KEEP_OFF)))
        assertEquals(listOf(SystemCentral.ADB_KEEP_OFF), cleared)
        assertEquals(
            PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE,
            send(mapOf(SystemCentral.CLEAR_OWN to SystemCentral.UI_LANGUAGE, "friendly_name" to "x")),
        )
        for (key in listOf("rest_api", "network_adb", RendererCentral.THEME)) {
            assertEquals(key, PanelAssistantCommandProcessor.CODE_INVALID_VALUE, send(mapOf(SystemCentral.CLEAR_OWN to key)))
        }
        assertEquals(PanelAssistantCommandProcessor.CODE_INVALID_VALUE, send(mapOf(RendererCentral.CLEAR_OWN to SystemCentral.UI_LANGUAGE)))
        assertEquals(listOf(SystemCentral.ADB_KEEP_OFF), cleared)
    }

    @Test fun `hello states central System support exactly with management`() {
        val identity = PanelAssistantHelloIdentity("d".repeat(64), "1.1.0", 1)
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1L, identity)).has("system_central"))
        val managed = JSONObject(PanelAssistantTransportProtocol.hello(1L, identity, PanelAssistantTransportProtocol.CAPABILITIES))
        assertEquals(1, managed.get("system_central"))
        assertEquals(1, managed.get("renderer_central"))
    }

    @Test fun `the status block reports fleet values typed and own keys`() {
        val config = config()
        config.setRaw(language, "de")
        config.setRaw(notifications, "true")
        config.setRaw(requireNotNull(SettingsRegistry.spec(SystemCentral.NETWORK_WARNING)), "false")
        config.setRaw(keepOff, "true")
        apply(config, 1, system(language = "fr", notifications = true, warning = false, keepOff = true))
        val status = SystemCentral.statusJson(config)
        val fleet = status.getJSONObject("fleet")
        assertEquals("fr", fleet.get(SystemCentral.UI_LANGUAGE))
        assertEquals(true, fleet.get(SystemCentral.NOTIFICATIONS))
        assertEquals(false, fleet.get(SystemCentral.NETWORK_WARNING))
        assertEquals(true, fleet.get(SystemCentral.ADB_KEEP_OFF))
        assertEquals(JSONArray(listOf(SystemCentral.UI_LANGUAGE)).toString(), status.getJSONArray("own").toString())
        assertFalse(status.has("ambient"))
    }

    @Test fun `forgetting the Home Assistant binding forgets every group's record`() {
        val config = config()
        config.setRaw(language, "de")
        apply(config, 1, system(), renderer())
        assertTrue(config.durableCommit { config.forgetHaRoutes(this) })
        for (group in CentralGroup.ALL) {
            assertFalse(group.SECTION, config.prefs.contains(group.FLEET_PREF))
            assertFalse(group.SECTION, config.prefs.contains(group.OWN_PREF))
        }
        assertEquals("de", config.getRaw(language))
    }
}
