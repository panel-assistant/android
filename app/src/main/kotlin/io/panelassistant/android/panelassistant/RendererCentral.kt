package io.panelassistant.android.panelassistant

import android.content.SharedPreferences
import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.config.SettingSpec
import io.panelassistant.android.config.SettingType
import io.panelassistant.android.config.SettingValue
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.config.Validation
import io.panelassistant.android.hasAndroidStatusBar
import io.panelassistant.android.hasNativeNavbar
import org.json.JSONArray
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * The central built-in renderer settings Panel Assistant keeps for every panel (`settings.renderer` in
 * `shared_settings.apply`), and this panel's own choices among them.
 *
 * Invariant: a panel shows its own value for a central key exactly when that key is in its own set; otherwise its
 * stored value converges to the All panels value. The four keys stay ordinary registry settings, so every reader (the
 * renderer, Configure, Home Assistant entities, backups) is unchanged; Panel Assistant's value is written through
 * them by [plan] and the server's reconcile, and the own set is kept where every write passes ([stageOwn], from
 * `Config.stage`). Both records are device-local: never exported, never restored, forgotten with the Home
 * Assistant binding.
 */
internal object RendererCentral {
    const val THEME = "dashboard_theme"
    const val IDLE_RETURN = "dashboard_idle_return_min"
    const val FULLSCREEN = "dashboard_fullscreen"
    const val NATIVE_KIOSK = "dashboard_native_kiosk"

    /** The central keys, in the order every list shows them. */
    val KEYS: List<String> = listOf(THEME, IDLE_RETURN, FULLSCREEN, NATIVE_KIOSK)

    /** The applied fleet values as a JSON object; `""` when the last apply carried none; missing before this build. */
    const val FLEET_PREF = "device_local_shared_settings_renderer"

    /** The central keys this panel holds its own value for, as a JSON array. */
    const val OWN_PREF = "device_local_renderer_own"

    /** The managed setting a Reset in Panel Assistant sends: its value names the key to follow All panels again. */
    const val CLEAR_OWN = "renderer_own_clear"

    private fun spec(key: String): SettingSpec = requireNotNull(SettingsRegistry.spec(key)) { "unknown central key $key" }

    /**
     * `settings.renderer` as sent, normalized through each setting's own validator; null when its shape is wrong.
     * All four keys are required; a theme is a string, the idle return an integer, the switches booleans.
     */
    fun parse(raw: Any?): Map<String, String>? {
        val json = raw as? JSONObject ?: return null
        val values = LinkedHashMap<String, String>()
        for (key in KEYS) {
            val value = json.opt(key) ?: return null
            val text = when (spec(key).type) {
                SettingType.BOOL -> (value as? Boolean)?.toString()
                SettingType.INT -> when (value) {
                    is Int -> value.toString()
                    is Long -> value.toString()
                    else -> null
                }
                else -> value as? String
            } ?: return null
            values[key] = normalize(key, text) ?: return null
        }
        return values
    }

    /** [raw] as the registry stores and reports it, or null when the setting refuses it (type, options, range). */
    fun normalize(key: String, raw: String): String? =
        (SettingValue.validate(spec(key), raw) as? Validation.Ok)?.normalized

    /** The applied fleet values; null when Panel Assistant sent none (or none was applied yet). */
    fun fleet(prefs: SharedPreferences): Map<String, String>? {
        val raw = prefs.getString(FLEET_PREF, null)?.takeIf(String::isNotEmpty) ?: return null
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return KEYS.mapNotNull { key -> (json.opt(key) as? String)?.let { key to it } }.toMap().takeIf { it.isNotEmpty() }
    }

    /** Whether this build recorded what the last applied revision carried for the renderer (the re-offer rule). */
    fun recorded(prefs: SharedPreferences): Boolean = prefs.contains(FLEET_PREF)

    fun own(prefs: SharedPreferences): Set<String> {
        val raw = prefs.getString(OWN_PREF, null) ?: return emptySet()
        val json = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
        return (0 until json.length()).mapNotNull { json.opt(it) as? String }.filter { it in KEYS }.toSet()
    }

    fun fleetJson(fleet: Map<String, String>?): String =
        fleet?.let { values -> JSONObject().apply { KEYS.forEach { key -> values[key]?.let { put(key, it) } } }.toString() } ?: ""

    fun ownJson(own: Set<String>): String = JSONArray(KEYS.filter { it in own }).toString()

    /** Whether this panel offers [key] at all (Hide Android system bars needs bars to hide). */
    fun available(config: Config, key: String): Boolean {
        val spec = SettingsRegistry.spec(key) ?: return false
        val caps = runCatching {
            Capabilities(hasNativeNavbar = config.hasNativeNavbar, hasAndroidStatusBar = config.hasAndroidStatusBar)
        }.getOrDefault(Capabilities())
        return spec.availableWhen(caps)
    }

    /** The current stored value of [key], as the registry reports it. */
    fun current(config: Config, key: String): String = config.getRaw(spec(key))

    /**
     * The own set the first fleet record starts with: every available key whose value differs from [fleet], so
     * nothing a panel shows changes when it first follows Panel Assistant.
     */
    fun firstOwn(
        fleet: Map<String, String>,
        current: (String) -> String,
        available: (String) -> Boolean,
    ): Set<String> = KEYS.filter { key -> available(key) && fleet[key] != null && current(key) != fleet[key] }.toSet()

    /**
     * Own sets staged into an editor not yet committed, so two central keys in one write both count. Matched by
     * identity (an editor need not implement equality) and held weakly, so an editor dropped uncommitted leaks
     * nothing.
     */
    private val staged = ArrayList<Pair<WeakReference<SharedPreferences.Editor>, Set<String>>>()

    /**
     * Keep the own set as a write of [spec] to [normalized] is staged into [editor]. Only while a fleet record
     * exists, only for an available key whose value changes: a write of the All panels value follows All panels again;
     * any other value becomes this panel's own. Reconcile writes the All panels value, so it never marks a key.
     */
    fun stageOwn(config: Config, editor: SharedPreferences.Editor, spec: SettingSpec, normalized: String) {
        if (spec.key !in KEYS) return
        val fleet = fleet(config.prefs) ?: return
        val target = fleet[spec.key] ?: return
        if (normalized == config.getRaw(spec)) return
        if (!available(config, spec.key)) return
        synchronized(staged) {
            staged.removeAll { it.first.get() == null }
            val index = staged.indexOfFirst { it.first.get() === editor }
            val own = if (index >= 0) staged[index].second else own(config.prefs)
            val next = if (normalized == target) own - spec.key else own + spec.key
            if (next == own) return
            if (index >= 0) staged[index] = staged[index].first to next else staged += WeakReference(editor) to next
            editor.putString(OWN_PREF, ownJson(next))
        }
    }

    /** The writes that bring this panel to the All panels values: available keys, not its own, whose value differs. */
    fun plan(
        fleet: Map<String, String>?,
        own: Set<String>,
        current: (String) -> String,
        available: (String) -> Boolean,
    ): Map<String, String> {
        if (fleet == null) return emptyMap()
        return KEYS.filter { key -> key !in own && available(key) && fleet[key] != null && current(key) != fleet[key] }
            .associateWith { fleet.getValue(it) }
    }

    fun plan(config: Config): Map<String, String> = config.synchronizedTransaction {
        plan(fleet(config.prefs), own(config.prefs), { current(config, it) }) { available(config, it) }
    }

    /** Whether writing [value] to [key] is still what All panels asks, checked under the store lock at the commit. */
    fun stillDue(config: Config, key: String, value: String): Boolean =
        fleet(config.prefs)?.get(key) == value && key !in own(config.prefs)

    /**
     * Remove [key] from the own set. Call under the store lock. False only when the own set could not be committed;
     * a key that was not own needs no write, so clearing it again is a success.
     */
    fun clearOwn(config: Config, key: String): Boolean {
        val own = own(config.prefs)
        if (key !in own) return true
        return config.durableCommit { putString(OWN_PREF, ownJson(own - key)) }
    }

    /**
     * What Panel Assistant and the Configure page read (`renderer_central`): the All panels values (null when none), the
     * keys this panel holds its own value for, those it does not offer, and whether Ambient can work here.
     */
    fun statusJson(config: Config): JSONObject = config.synchronizedTransaction {
        val fleet = fleet(config.prefs)
        JSONObject()
            .put("fleet", fleet?.let { values ->
                JSONObject().apply {
                    KEYS.forEach { key ->
                        val value = values[key] ?: return@forEach
                        when (spec(key).type) {
                            SettingType.BOOL -> put(key, value.toBoolean())
                            SettingType.INT -> put(key, value.toLong())
                            else -> put(key, value)
                        }
                    }
                }
            } ?: JSONObject.NULL)
            .put("own", JSONArray(if (fleet == null) emptyList() else KEYS.filter { it in own(config.prefs) }))
            .put("unavailable", JSONArray(KEYS.filterNot { available(config, it) }))
            .put("ambient", config.autoBrightness)
    }
}
