package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.control.ControlApplyOutcome
import io.panelassistant.android.control.settleTouchSoundAtStart
import io.panelassistant.android.fakePreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which panels follow the All panels behaviour settings from the start; [SystemCentralTest] covers the shared mechanism. */
class BehaviourCentralTest {
    private val rooted = Capabilities(appCanSu = true, networkAdb = true, canControlBootChime = true)

    private fun config(capabilities: Capabilities = rooted) =
        Config(fakePreferences(emptyMap()).instance).also { it.observedCapabilities = { capabilities } }

    private fun apply(config: Config, value: Boolean, revision: Long = 1) {
        val section = JSONObject().apply { BehaviourCentral.KEYS.forEach { put(it, value) } }
        val args = JSONObject().put("id", "rev").put("revision", revision).put("settings", JSONObject().put("behaviour", section))
        assertEquals("applied", PanelAssistantSharedSettings.apply(args, PanelAssistantSharedSettingsStore.of(config), false) { true }.outcome)
    }

    private fun start(config: Config, recorded: Boolean? = null) =
        settleTouchSoundAtStart(config, recorded, observedHardware = true, registryDefault = true) { _, _ -> ControlApplyOutcome.APPLIED }

    private fun unavailable(config: Config, capabilities: Capabilities) =
        BehaviourCentral.statusJson(config, capabilities).getJSONArray("unavailable").let { list -> (0 until list.length()).map(list::getString) }

    @Test fun `a new panel follows every setting, touch sound included`() {
        val config = config()
        start(config)
        apply(config, false)
        assertEquals(emptySet<String>(), BehaviourCentral.own(config.prefs))
        assertEquals(setOf("dark_mode", "touch_sound", "silence_boot_chime"), BehaviourCentral.plan(config, rooted).keys)
    }

    @Test fun `a touch sound chosen on the panel, or carried over from an older app, stays its own`() {
        val chosen = config()
        start(chosen)
        chosen.setRaw(requireNotNull(SettingsRegistry.spec("touch_sound")), "true")
        val upgraded = config().also { start(it, recorded = true) }
        for (config in listOf(chosen, upgraded)) {
            apply(config, false)
            assertEquals(setOf("touch_sound"), BehaviourCentral.own(config.prefs))
        }
    }

    @Test fun `a panel says which settings it cannot offer and is never written them`() {
        val android10 = Capabilities(hasSystemDarkMode = true)
        val config = config(android10)
        apply(config, true)
        assertEquals(listOf("dark_mode", "silence_boot_chime", "kiosk_lock"), unavailable(config, android10))
        apply(config, false, 2)
        assertEquals(setOf("touch_sound"), BehaviourCentral.plan(config, android10).keys)
        assertEquals(emptyList<String>(), unavailable(config(), rooted))
    }

    @Test fun `a choice made while root is not reachable yet is kept`() {
        val booting = Capabilities(appCanSu = true)
        val config = config(booting)
        apply(config, true)
        config.setSilenceBootChime(false)
        config.commitKioskLock(true)
        config.commitKioskLock(false)
        assertEquals(setOf("silence_boot_chime", "kiosk_lock"), BehaviourCentral.own(config.prefs))
    }
}
