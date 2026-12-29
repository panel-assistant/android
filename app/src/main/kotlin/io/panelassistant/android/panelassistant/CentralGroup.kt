package io.panelassistant.android.panelassistant

import android.content.SharedPreferences
import android.os.Build
import io.panelassistant.android.Config
import io.panelassistant.android.audio.MicrophonePresence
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
 * One group of settings Panel Assistant keeps centrally for every panel (a section of `shared_settings.apply`), and
 * this panel's own choices among them. Each group is one declaration: [RendererCentral], [SystemCentral],
 * [BluetoothCentral], [AssistCentral] and [BehaviourCentral].
 *
 * Invariant: a panel shows its own value for a central key exactly when that key is in its group's own set;
 * otherwise its stored value converges to the All panels value. The keys stay ordinary registry settings, so every
 * reader (the renderer, Configure, Home Assistant entities, backups) is unchanged; Panel Assistant's value is written
 * through them by [plan] and the server's reconcile, and the own set is kept where every write passes ([stageOwn],
 * from `Config.stage`). Both records are device-local: never exported, never restored, forgotten with the Home
 * Assistant binding.
 */
internal open class CentralGroup(
    /** The section of `shared_settings.apply` that carries the group's All panels values. */
    val SECTION: String,
    /** The central keys, in the order every list shows them. */
    val KEYS: List<String>,
    /** The applied fleet values as a JSON object; `""` when the last apply carried none; missing before this build. */
    val FLEET_PREF: String,
    /** The central keys this panel holds its own value for, as a JSON array. */
    val OWN_PREF: String,
    /** The managed setting a Reset sends: its value names the key to follow All panels again. */
    val CLEAR_OWN: String,
    /** The hello field that says this panel follows the group, and the status block's name. */
    val STATUS: String,
    /**
     * Live keys whose reconcile runs their live handler, as a managed write does. Every other live key takes effect
     * from its stored value alone, so its reconcile only commits it, guarded under the store lock.
     */
    val reconcileThroughHandler: Set<String> = emptySet(),
    /**
     * Live keys with hardware behind them, brought to the All panels value by the command worker's own handler
     * (`PanelCommandDispatcher.applyCentral`), which stores it only once it took effect: until then it stays due.
     */
    val reconcileOnWorker: Set<String> = emptySet(),
    /** Whether a section naming a key outside [KEYS] is refused whole, rather than the extra key ignored. */
    private val strict: Boolean = false,
    /**
     * Whether a setting nobody ever stored here follows All panels from the first record on, so a new panel takes
     * them. Otherwise the default it shows is kept as its own when All panels differs.
     */
    private val followUnset: Boolean = false,
) {
    private fun spec(key: String): SettingSpec = requireNotNull(SettingsRegistry.spec(key)) { "unknown central key $key" }

    /**
     * The section as sent, normalized through each setting's own validator; null when its shape is wrong. Every key
     * is required; an enum or text is a string, an integer an integer, a switch a boolean.
     */
    fun parse(raw: Any?): Map<String, String>? {
        val json = raw as? JSONObject ?: return null
        if (strict && json.keys().asSequence().any { it !in KEYS }) return null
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

    /** Whether this build recorded what the last applied revision carried for this group (the re-offer rule). */
    fun recorded(prefs: SharedPreferences): Boolean = prefs.contains(FLEET_PREF)

    fun own(prefs: SharedPreferences): Set<String> {
        val raw = prefs.getString(OWN_PREF, null) ?: return emptySet()
        val json = runCatching { JSONArray(raw) }.getOrNull() ?: return emptySet()
        return (0 until json.length()).mapNotNull { json.opt(it) as? String }.filter { it in KEYS }.toSet()
    }

    fun fleetJson(fleet: Map<String, String>?): String =
        fleet?.let { values -> JSONObject().apply { KEYS.forEach { key -> values[key]?.let { put(key, it) } } }.toString() } ?: ""

    fun ownJson(own: Set<String>): String = JSONArray(KEYS.filter { it in own }).toString()

    /**
     * Whether this panel offers [key] at all, judged on [observed], the panel's real capabilities, when the caller
     * holds them; otherwise on the last ones the server observed ([capabilities]). A switch counts as offered when it
     * can be turned on; [value] asks about one value instead (kiosk lock needs root to lock, never to unlock).
     */
    fun available(config: Config, key: String, observed: Capabilities? = null, value: String = "true"): Boolean {
        val spec = SettingsRegistry.spec(key) ?: return false
        val capabilities = capabilities(config, observed)
        return spec.availableWhen(capabilities) && spec.valueRequires(value, capabilities)
    }

    /**
     * Whether [key] can be this panel's own: [available] with every runtime capability assumed present, so only the
     * panel's profile (its navigation bars) decides. A runtime capability can read false for a while (root not yet
     * reachable at a start), and a value kept then must not later be overwritten as one the panel was following.
     */
    fun offered(config: Config, key: String): Boolean = available(config, key, ASSUMED_PRESENT)

    /** Whether the first record may keep [key] as this panel's own: [offered], and chosen here if the group asks. */
    fun ownAtFirst(config: Config, key: String): Boolean =
        offered(config, key) && (!followUnset || chosen(config, key))

    /** Whether somebody set [key] on this panel, rather than nobody having stored it. */
    protected open fun chosen(config: Config, key: String): Boolean = config.prefs.contains(key)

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
     * any other value becomes this panel's own. Reconcile writes the All panels value, so it never marks a key. A key
     * with hardware behind it can wait for its All panels value while still storing the old one ([reconcileOnWorker]):
     * choosing that old value here is a choice too, so it is kept although nothing changes.
     */
    fun stageOwn(config: Config, editor: SharedPreferences.Editor, spec: SettingSpec, normalized: String) {
        if (spec.key !in KEYS) return
        val fleet = fleet(config.prefs) ?: return
        val target = fleet[spec.key] ?: return
        if (normalized == config.getRaw(spec) && (normalized == target || spec.key !in reconcileOnWorker)) return
        if (!offered(config, spec.key)) return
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

    /** [plan] for this panel, judged on [observed] capabilities when the caller holds them. */
    fun plan(config: Config, observed: Capabilities? = null): Map<String, String> = config.synchronizedTransaction {
        val fleet = fleet(config.prefs)
        plan(fleet, own(config.prefs), { current(config, it) }) { available(config, it, observed, fleet?.get(it) ?: "true") }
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
     * What Panel Assistant and the Configure page read ([STATUS]): the All panels values (null when none), the keys
     * this panel holds its own value for, and those it does not offer, judged on [observed] capabilities when the
     * caller holds them.
     */
    fun statusJson(config: Config, observed: Capabilities? = null): JSONObject = config.synchronizedTransaction {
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
            .put("unavailable", JSONArray(KEYS.filterNot { available(config, it, observed) }))
            .also { extraStatus(config, it) }
    }

    /** Fields a group adds to its status block. */
    protected open fun extraStatus(config: Config, status: JSONObject) {}

    companion object {
        /** Every central group, in the order the panel records, reconciles and reports them. */
        val ALL: List<CentralGroup> get() = listOf(RendererCentral, SystemCentral, BluetoothCentral, AssistCentral, BehaviourCentral)

        /** Runtime capabilities assumed present: what [offered] and the reconcile's first look judge on. */
        val ASSUMED_PRESENT = Capabilities(
            networkAdb = true, hasBluetoothLe = true, microphone = MicrophonePresence.PROVEN,
            appCanSu = true, canControlBootChime = true,
        )

        /** The group [key] belongs to; null for a setting no group holds. */
        fun of(key: String): CentralGroup? = ALL.firstOrNull { key in it.KEYS }

        /**
         * The capabilities availability is judged on: [observed] when the caller holds the panel's real ones, else
         * the last the server observed ([Config.observedCapabilities], read without probing). The navigation facts
         * come from the panel's profile either way, and what never changes while the app runs (whether its profile
         * has root, whether Android has its own dark mode) from the last observation even where [ASSUMED_PRESENT] is
         * asked about. Before the first observation a runtime fact counts as present.
         * Reconcile, the only writer of All panels values, always passes the real capabilities, so nothing is
         * written on a guess; own-set upkeep uses [offered].
         */
        fun capabilities(config: Config, observed: Capabilities? = null): Capabilities {
            val last = runCatching { config.observedCapabilities() }.getOrNull()
            val known = observed ?: last ?: ASSUMED_PRESENT
            val base = known.copy(
                appCanSu = last?.appCanSu ?: known.appCanSu,
                hasSystemDarkMode = last?.hasSystemDarkMode ?: (known.hasSystemDarkMode || Build.VERSION.SDK_INT >= 29),
            )
            return runCatching {
                base.copy(hasNativeNavbar = config.hasNativeNavbar, hasAndroidStatusBar = config.hasAndroidStatusBar)
            }.getOrDefault(base)
        }
    }
}

/** The central built-in renderer settings (`settings.renderer`, `renderer_central`). */
internal object RendererCentral : CentralGroup(
    SECTION = "renderer",
    KEYS = listOf("dashboard_theme", "dashboard_idle_return_min", "dashboard_fullscreen", "dashboard_native_kiosk"),
    FLEET_PREF = "device_local_shared_settings_renderer",
    OWN_PREF = "device_local_renderer_own",
    CLEAR_OWN = "renderer_own_clear",
    STATUS = "renderer_central",
) {
    const val THEME = "dashboard_theme"
    const val IDLE_RETURN = "dashboard_idle_return_min"
    const val FULLSCREEN = "dashboard_fullscreen"
    const val NATIVE_KIOSK = "dashboard_native_kiosk"

    /** Whether Ambient can work here: false means Ambient follows Home Assistant on this panel. */
    override fun extraStatus(config: Config, status: JSONObject) {
        status.put("ambient", config.autoBrightness)
    }
}

/**
 * The central System settings (`settings.system`, `system_central`). REST API stays out: only the owner sets it,
 * on the panel. Keep ADB off reconciles through its live handler, so an All panels On closes ADB and turns Network
 * ADB off as the switch does; turning Network ADB on here stores Keep ADB off Off through `Config.stage`, which
 * makes it this panel's own while All panels says On.
 */
internal object SystemCentral : CentralGroup(
    SECTION = "system",
    KEYS = listOf("ui_language", SettingsRegistry.PANEL_NOTIFICATIONS_KEY, "dashboard_network_warning", "adb_keep_off"),
    FLEET_PREF = "device_local_shared_settings_system",
    OWN_PREF = "device_local_system_own",
    CLEAR_OWN = "system_own_clear",
    STATUS = "system_central",
    reconcileThroughHandler = setOf("adb_keep_off"),
    strict = true,
) {
    const val UI_LANGUAGE = "ui_language"
    const val NOTIFICATIONS = SettingsRegistry.PANEL_NOTIFICATIONS_KEY
    const val NETWORK_WARNING = "dashboard_network_warning"
    const val ADB_KEEP_OFF = "adb_keep_off"
}

/**
 * The central Bluetooth proxy switch (`settings.bluetooth`, `bluetooth_central`): one household choice, which every
 * panel with a Bluetooth radio follows unless its owner chose otherwise on it. Its reconcile commits the value and
 * then has the scan look at it (`ServerNetworkInputs.storedOutsideCommand`), which never brings up Android's
 * permission page on a panel nobody is standing at. Not part of [SystemCentral], whose released parser refuses a
 * section with a key it does not know.
 */
internal object BluetoothCentral : CentralGroup(
    SECTION = "bluetooth",
    KEYS = listOf("bluetooth_proxy"),
    FLEET_PREF = "device_local_shared_settings_bluetooth",
    OWN_PREF = "device_local_bluetooth_own",
    CLEAR_OWN = "bluetooth_own_clear",
    STATUS = "bluetooth_central",
    followUnset = true,
) {
    const val PROXY = "bluetooth_proxy"
}

/** The central Assist sounds (`settings.assist`, `assist_central`), apart from the voice record, which allows no panel its own value. */
internal object AssistCentral : CentralGroup(
    SECTION = "assist",
    KEYS = listOf("voice_thinking_sound"),
    FLEET_PREF = "device_local_shared_settings_assist",
    OWN_PREF = "device_local_assist_own",
    CLEAR_OWN = "assist_own_clear",
    STATUS = "assist_central",
    followUnset = true,
)

/**
 * How the panel itself behaves (`settings.behaviour`, `behaviour_central`): dark mode, touch sound, the silenced boot
 * chime and Lock Android to dashboard. Dark mode takes effect as a Configure save does; the others drive hardware, so
 * the command worker applies them. A panel unlocked by its owner, by any door, keeps its own Off: All panels never
 * locks it again until its Reset.
 */
internal object BehaviourCentral : CentralGroup(
    SECTION = "behaviour",
    KEYS = listOf("dark_mode", "touch_sound", "silence_boot_chime", "kiosk_lock"),
    FLEET_PREF = "device_local_shared_settings_behaviour",
    OWN_PREF = "device_local_behaviour_own",
    CLEAR_OWN = "behaviour_own_clear",
    STATUS = "behaviour_central",
    reconcileOnWorker = setOf("touch_sound", "silence_boot_chime", "kiosk_lock"),
    followUnset = true,
) {
    const val DARK_MODE = "dark_mode"
    const val TOUCH_SOUND = "touch_sound"
    const val BOOT_CHIME = "silence_boot_chime"
    const val KIOSK = "kiosk_lock"

    /** Every panel stores a touch sound at its first start; one read from Android is nobody's choice. */
    override fun chosen(config: Config, key: String): Boolean =
        super.chosen(config, key) && !(key == TOUCH_SOUND && config.touchSoundUnchosen)
}
