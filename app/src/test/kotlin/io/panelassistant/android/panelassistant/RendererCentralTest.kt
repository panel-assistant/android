package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.EvdevButton
import io.panelassistant.android.device.LedMechanism
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.fakePreferences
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
 * Central built-in renderer settings, through the entry points Panel Assistant and the panel's own writers use:
 * `shared_settings.apply`, the registry's own writes, the managed `renderer_own_clear` and the status block.
 */
class RendererCentralTest {
    private val theme = requireNotNull(SettingsRegistry.spec(RendererCentral.THEME))
    private val idle = requireNotNull(SettingsRegistry.spec(RendererCentral.IDLE_RETURN))
    private val fullscreen = requireNotNull(SettingsRegistry.spec(RendererCentral.FULLSCREEN))
    private val kiosk = requireNotNull(SettingsRegistry.spec(RendererCentral.NATIVE_KIOSK))

    private fun config(values: Map<String, Any?> = emptyMap(), navbar: Boolean = false) =
        Config(fakePreferences(values).instance).also { if (navbar) it.attachProfile(NavbarProfile) }

    /** Defaults match the registry defaults, so a test names only the values that differ. */
    private fun renderer(theme: Any = "Follow Home Assistant", idle: Any = 0, fullscreen: Any = true, kiosk: Any = false) = JSONObject()
        .put(RendererCentral.THEME, theme).put(RendererCentral.IDLE_RETURN, idle)
        .put(RendererCentral.FULLSCREEN, fullscreen).put(RendererCentral.NATIVE_KIOSK, kiosk)

    private fun apply(config: Config, revision: Long, renderer: JSONObject?): PanelAssistantManageReply {
        val settings = JSONObject().apply { renderer?.let { put("renderer", it) } }
        val args = JSONObject().put("id", "rev").put("revision", revision).put("settings", settings)
        return PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(config), false) { true }
    }

    private fun own(config: Config) = RendererCentral.own(config.prefs)

    @Test fun `a first fleet record keeps every differing value as this panel's own and changes no value`() {
        val config = config(navbar = true)
        config.setRaw(theme, "Dark")
        config.setRaw(kiosk, "true")
        config.setRaw(fullscreen, "false")
        assertEquals("applied", apply(config, 1, renderer(theme = "Light", idle = 0, fullscreen = true, kiosk = false)).outcome)

        assertEquals(setOf(RendererCentral.THEME, RendererCentral.NATIVE_KIOSK, RendererCentral.FULLSCREEN), own(config))
        assertEquals("Dark", config.getRaw(theme))
        assertEquals("true", config.getRaw(kiosk))
        assertEquals("false", config.getRaw(fullscreen))
        assertEquals("Light", RendererCentral.fleet(config.prefs)?.get(RendererCentral.THEME))
        // Nothing left to bring to the All panels value: every difference is the panel's own.
        assertEquals(emptyMap<String, String>(), RendererCentral.plan(config))
    }

    @Test fun `a key the panel does not offer is never marked own nor planned`() {
        val config = config(navbar = false)
        assertFalse(RendererCentral.available(config, RendererCentral.FULLSCREEN))
        apply(config, 1, renderer(fullscreen = false, theme = "Follow Home Assistant", idle = 0))
        assertFalse(RendererCentral.FULLSCREEN in own(config))
        assertFalse(RendererCentral.FULLSCREEN in RendererCentral.plan(config))
        // A local write of it (a restore, say) does not make it own either: the All panels value is false, so false then
        // true is one write of the All panels value and one of another value.
        for (value in listOf("false", "true")) {
            config.setRaw(fullscreen, value)
            assertEquals(value, config.getRaw(fullscreen))
            assertFalse(RendererCentral.FULLSCREEN in own(config))
        }
        val status = RendererCentral.statusJson(config)
        assertEquals(listOf(RendererCentral.FULLSCREEN), status.getJSONArray("unavailable").let { a -> (0 until a.length()).map(a::getString) })
    }

    @Test fun `a later record keeps the own set and plans the followed keys only`() {
        val config = config(navbar = true)
        config.setRaw(theme, "Dark")
        apply(config, 1, renderer(theme = "Light", fullscreen = false))
        assertEquals(setOf(RendererCentral.THEME), own(config))
        assertEquals(mapOf(RendererCentral.FULLSCREEN to "false"), RendererCentral.plan(config))
        apply(config, 2, renderer(theme = "Ambient", idle = 15, fullscreen = false))
        assertEquals(setOf(RendererCentral.THEME), own(config))
        assertEquals(mapOf(RendererCentral.IDLE_RETURN to "15", RendererCentral.FULLSCREEN to "false"), RendererCentral.plan(config))
    }

    @Test fun `an apply without renderer drops the All panels record and own set but keeps every value`() {
        val config = config()
        config.setRaw(theme, "Dark")
        apply(config, 1, renderer())
        assertEquals(setOf(RendererCentral.THEME), own(config))
        apply(config, 2, null)
        assertEquals("", config.prefs.getString(RendererCentral.FLEET_PREF, null))
        assertEquals(emptySet<String>(), own(config))
        assertNull(RendererCentral.fleet(config.prefs))
        assertEquals("Dark", config.getRaw(theme))
        // With no fleet, a local change marks nothing.
        config.setRaw(theme, "Light")
        assertEquals(emptySet<String>(), own(config))
        assertTrue(RendererCentral.statusJson(config).isNull("fleet"))
    }

    @Test fun `a revision recorded by a build that never read renderer is offered as none`() {
        // An older build recorded revision 4 and left no renderer marker.
        val config = config(mapOf(
            "device_local_shared_settings_id" to "rev", "device_local_shared_settings_revision" to 4L,
            "device_local_shared_settings_gestures" to "{}",
        ))
        val store = PanelAssistantSharedSettingsStore.of(config)
        assertNull(store.applied())
        assertEquals(0, PanelAssistantSharedSettings.offer(store).length())
        apply(config, 4, renderer())
        assertNotNull(store.applied())
        // A record that carried no renderer section still counts as read.
        apply(config, 5, null)
        assertEquals(5L, store.applied()?.revision)
    }

    @Test fun `a renderer section of the wrong shape refuses the whole apply and records nothing`() {
        val bad = listOf(
            renderer().apply { remove(RendererCentral.NATIVE_KIOSK) },
            renderer(theme = "Purple"),
            renderer(idle = "10"),
            renderer(idle = 10.5),
            renderer(idle = 1441),
            renderer(idle = -1),
            renderer(fullscreen = "true"),
            renderer(kiosk = 1),
        )
        for (section in bad) {
            val config = config()
            val reply = apply(config, 1, section)
            assertEquals(section.toString(), PanelAssistantCommandProcessor.CODE_INVALID_VALUE, reply.code)
            assertFalse(RendererCentral.recorded(config.prefs))
        }
        val config = config()
        assertEquals("applied", apply(config, 1, renderer(idle = 1440)).outcome)
    }

    /** Every registry writer passes Config.stage: a local value joins own, the All panels value leaves it. */
    @Test fun `local writes of a central key keep the own set through setRaw and commitRaw`() {
        val writers: List<Pair<String, (Config, String) -> Unit>> = listOf(
            "setRaw" to { c, v -> c.setRaw(idle, v) },
            "commitRaw" to { c, v -> assertTrue(c.commitRaw(idle, v)) },
            "durableCommit+stage" to { c, v -> assertTrue(c.durableCommit { c.stage(this, idle, v) }) },
        )
        for ((name, write) in writers) {
            val config = config()
            apply(config, 1, renderer())
            assertEquals(name, emptySet<String>(), own(config))
            write(config, "25")
            assertEquals(name, setOf(RendererCentral.IDLE_RETURN), own(config))
            write(config, "30")
            assertEquals(name, setOf(RendererCentral.IDLE_RETURN), own(config))
            write(config, "0")
            assertEquals(name, emptySet<String>(), own(config))
        }
    }

    @Test fun `two central keys staged in one commit both join own`() {
        val config = config()
        apply(config, 1, renderer())
        assertTrue(config.durableCommit {
            config.stage(this, theme, "Dark")
            config.stage(this, kiosk, "true")
        })
        assertEquals(setOf(RendererCentral.THEME, RendererCentral.NATIVE_KIOSK), own(config))
    }

    @Test fun `renderer_own_clear must be the only key and name a central setting`() = runBlocking {
        val cleared = mutableListOf<String>()
        suspend fun send(settings: Map<String, String>) = PanelAssistantManagedSettings.apply(
            settings, admit = { true }, validate = { it }, commit = { _, _ -> true },
            clearRendererOwn = { key, _ -> cleared += key; null },
        )
        assertNull(send(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME)))
        assertEquals(listOf(RendererCentral.THEME), cleared)
        assertEquals(
            PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE,
            send(mapOf(RendererCentral.CLEAR_OWN to RendererCentral.THEME, "friendly_name" to "x")),
        )
        assertEquals(PanelAssistantCommandProcessor.CODE_INVALID_VALUE, send(mapOf(RendererCentral.CLEAR_OWN to "dashboard_zoom")))
        assertEquals(listOf(RendererCentral.THEME), cleared)
    }

    @Test fun `clearing own is a repeatable no-op for a key that is not own`() {
        val config = config()
        config.setRaw(theme, "Dark")
        apply(config, 1, renderer(theme = "Light"))
        assertTrue(config.synchronizedTransaction { RendererCentral.clearOwn(config, RendererCentral.THEME) })
        assertEquals(emptySet<String>(), own(config))
        assertTrue(config.synchronizedTransaction { RendererCentral.clearOwn(config, RendererCentral.THEME) })
        assertEquals(mapOf(RendererCentral.THEME to "Light"), RendererCentral.plan(config))
    }

    @Test fun `clearing own reports a commit the store refused`() {
        val prefs = fakePreferences()
        val config = Config(prefs.instance)
        config.setRaw(theme, "Dark")
        apply(config, 1, renderer(theme = "Light"))
        prefs.commitsSucceed.set(false)
        assertFalse(config.synchronizedTransaction { RendererCentral.clearOwn(config, RendererCentral.THEME) })
        assertEquals(setOf(RendererCentral.THEME), own(config))
    }

    @Test fun `the status block reports fleet values typed, own keys and ambient`() {
        val config = config(navbar = true)
        config.setRaw(theme, "Dark")
        config.setRaw(idle, "0")
        apply(config, 1, renderer(theme = "Light", idle = 10, fullscreen = true, kiosk = false))
        val status = RendererCentral.statusJson(config)
        val fleet = status.getJSONObject("fleet")
        assertEquals("Light", fleet.get(RendererCentral.THEME))
        assertEquals(10L, (fleet.get(RendererCentral.IDLE_RETURN) as Number).toLong())
        assertEquals(true, fleet.get(RendererCentral.FULLSCREEN))
        assertEquals(false, fleet.get(RendererCentral.NATIVE_KIOSK))
        assertEquals(JSONArray(listOf(RendererCentral.THEME, RendererCentral.IDLE_RETURN)).toString(),
            status.getJSONArray("own").toString())
        assertEquals(0, status.getJSONArray("unavailable").length())
        assertEquals(false, status.get("ambient"))
    }

    /** The session's apply handler asks the panel to bring itself to the All panels values once an apply took effect. */
    @Test fun `an applied shared settings revision asks for a reconcile and a refused one does not`() {
        val config = config()
        var asked = 0
        val management = PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, onRendererFleet = { asked++ })
        val requests = PanelAssistantManagementRequests(
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), management,
            PanelAssistantSession(5, "current", listOf("management"), "1"), { 0L },
            sharedSettings = PanelAssistantSharedSettingsStore.of(config),
        )
        fun send(commandId: String, revision: Long, renderer: JSONObject) = requests.onRequest(PanelAssistantSessionEvent.Manage(
            commandId, "current", PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY, null, 10_000,
            JSONObject().put("id", "rev").put("revision", revision).put("settings", JSONObject().put("renderer", renderer)),
        ))
        send("bad", 1, renderer(theme = "Purple"))
        assertEquals("refused", JSONObject(requireNotNull(requests.next(1L))).getString("outcome"))
        assertEquals(0, asked)
        send("good", 2, renderer(theme = "Light"))
        assertEquals("applied", JSONObject(requireNotNull(requests.next(2L))).getString("outcome"))
        assertEquals(1, asked)
        requests.close()
    }

    private object NavbarProfile : DeviceProfile {
        override val id = "renderer-central-navbar"
        override val revision = "1"
        override val displayName = "Navbar panel"
        override val socClass = "unknown"
        override val suForm = SuForm.NONE
        override val appCanSu = false
        override val usesDaemon = false
        override val hasNativeNavbar: Boolean? = true
        override val ledMechanism = LedMechanism.NONE
        override val screenOff = ScreenOff.BRIGHTNESS_ZERO
        override val zigbeeGatewayDir: String? = null
        override val relayBase: String? = null
        override val buttonLedGpioBase: Int? = null
        override val manufacturer: String? = null
        override val model: String? = null
        override val evdevButtons = emptyList<EvdevButton>()
        override val cpuGovernors: Map<String, String>? = null
    }
}
