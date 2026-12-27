package io.panelassistant.android.config

import io.panelassistant.android.assist.wakeword.SpeechGate
import io.panelassistant.android.assist.wakeword.WakeWordCatalog
import io.panelassistant.android.audio.MicrophoneGain
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.util.AndroidInput
import io.panelassistant.android.util.DashboardPath
import io.panelassistant.android.util.DashboardTheme
import io.panelassistant.android.gesture.PanelGestures
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.Locale

/** A legacy serialized JSON null is not an area request. Keep every other name unchanged. */
/** The panel-id shape: lowercase letters and digits joined by single underscores. The validator and the
 *  generated default both apply it, so a generated id and a typed one are spelled by one rule. */
internal fun panelIdSlug(raw: String): String = raw.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "_").trim('_')

internal fun isLiteralNullAreaName(raw: String): Boolean = raw.trim().equals("null", ignoreCase = true)

internal fun normalizedHaAreaName(raw: String): String =
    raw.trim().takeUnless(::isLiteralNullAreaName).orEmpty()

/**
 * The authoritative, ordered list of ha-paneld settings. Adding a setting here makes it appear in the
 * HTTP config API + generated form, in bundles + revisions, and (when [SettingSpec.ha] is set and the
 * panel exposes it) as a Home Assistant entity — with no per-key wiring in three places.
 *
 * Coverage note: this first pass registers the settings whose current value is **Config-backed**
 * (read directly from durable config state). Controller-sourced entities (touch sound, CPU profile,
 * network ADB, zigbee), option-driven selects (navbar/cpu), the core controls (screen/led/volume/
 * navigate), read-only sensors, dynamic relay/button-LED entities, and the action buttons are
 * channels registered by the state core (they are not "settings" or need a runtime value provider);
 * they are gated in by capability when the channel is described.
 */
object SettingsRegistry {

    private fun SettingSpec.percentageChannel() = copy(ha = haEntity("number", key) {
        range(intRange.first, intRange.last, requireNotNull(step).toInt())
        unit("%")
        entityCategory("config")
    })

    /**
     * The specs the generated Configure form is built from.
     *
     * Settable settings plus the read-only HA sensors, which carry no editable value but still render an
     * expose pip. `hidden` specs are excluded outright: that is what makes a setting API-only, and with
     * every spec of a group hidden the group has no fields and therefore renders no card at all. The
     * Voice group relies on exactly that to ship unsurfaced, so this predicate is a release-visibility
     * decision and not merely a rendering detail.
     */
    fun schemaVisibleSpecs(): List<SettingSpec> =
        SPECS.filter { (!it.readOnly || it.ha != null) && !it.hidden }

    /**
     * [schemaVisibleSpecs] in presentation order for this panel: each spec whose
     * [SettingSpec.promoteWhen] holds moves to the front of its group, ahead of the specs it would
     * otherwise follow; every other spec keeps its declared position.
     */
    fun schemaVisibleSpecs(caps: Capabilities): List<SettingSpec> {
        val specs = schemaVisibleSpecs()
        val promoted = specs.filter { it.promoteWhen(caps) }
        if (promoted.isEmpty()) return specs
        val out = ArrayList<SettingSpec>(specs.size)
        specs.forEach { spec ->
            if (spec in promoted) return@forEach
            promoted.filter { it.group == spec.group && it !in out }.forEach(out::add)
            out.add(spec)
        }
        promoted.filter { it !in out }.forEach(out::add)
        return out
    }

    /** Validate a partial update against the effective automatic range before any value commits. */
    fun automaticBrightnessBoundsError(values: Map<String, String>, currentMinimum: Int, currentMaximum: Int): String? {
        if ("auto_brightness_minimum_percent" !in values && "auto_brightness_maximum_percent" !in values) return null
        val minimum = values["auto_brightness_minimum_percent"]?.toIntOrNull() ?: currentMinimum
        val maximum = values["auto_brightness_maximum_percent"]?.toIntOrNull() ?: currentMaximum
        return if (maximum > minimum) null else "auto_brightness_maximum_percent: must be above the minimum level"
    }

    /** Bump whenever the persisted shape changes; drives bundle migration. */
    const val SCHEMA = 19
    const val MAX_PANEL_ID_CHARS = 63
    const val DEFAULT_SILENCE_BOOT_CHIME = true
    const val DEFAULT_ADDRESS_FAMILY = "Automatic"
    const val ADDRESS_FAMILY_KEY = "network_address_family"
    internal const val HA_TIME_SYNC_KEY = "ha_time_sync"
    internal const val STOP_FIRMWARE_LOG_RECORDER_KEY = "stop_firmware_log_recorder"
    internal const val ZIGBEE_SUPERVISION_KEY = "zigbee_supervision"
    internal const val PANEL_NOTIFICATIONS_KEY = "notifications_enabled"
    /** The address family key before schema 15, carried forward by migration. */
    const val LEGACY_ADDRESS_FAMILY_KEY = "mqtt_address_family"
    const val DEFAULT_UI_LANGUAGE = "auto"
    val UI_LANGUAGES: List<String> = listOf(DEFAULT_UI_LANGUAGE) + AppLocale.RELEASE_LOCALES

    /**
     * Lowest automatic screen percentage the actuator can actually distinguish, and therefore the floor
     * of the Minimum level control. Raw brightness is floored at BrightnessController.MIN_VISIBLE (10 of
     * 255) so a dim command can never blank the panel, which means every percentage below this one
     * resolves to that same raw level: the control would appear to move while the screen did not.
     *
     * Derived as ceil(MIN_VISIBLE * 100 / 255) = ceil(3.92) = 4. Kept as a literal rather than computed
     * from the controller so the config package does not depend on the control package; the equality is
     * enforced by test instead, which fails if either number moves.
     */
    const val MINIMUM_AUTOMATIC_PERCENT = 4

    /**
     * Highest automatic floor the Minimum level control offers. 99 rather than 100 because at 100 the
     * floor reaches full brightness and automatic control has no range left to act in — enabled, but
     * indistinguishable from switched off. Unlike the lower bound this is a judgement, not a derivation.
     */
    const val MAX_AUTOMATIC_MINIMUM_PERCENT = 99

    /**
     * Schema 6 carries the adaptive response under a NEW key rather than redefining the schema-5 one.
     *
     * The scales are incompatible: schema 5 read 100 as double response, schema 6 reads it as full
     * response. Older builds deliberately tolerate a newer bundle and keep the values they recognise, so
     * reusing the key would let a rollback or a cross-version import read a schema-6 number under
     * schema-5 meaning and then make that reading durable at its next migration. A distinct key cannot be
     * misread: a schema-5 build simply does not know it and falls back to its own stored value.
     */
    const val RESPONSE_PERCENT_KEY = "auto_brightness_response_percent"

    /** Storage keys the network ADB and Zigbee controllers used beside their setting's own key, mapped to
     *  that key. The live-store migration carries each value across and removes the old key. */
    val LEGACY_CONTROLLER_KEYS: Map<String, String> = mapOf(
        "network_adb_enabled" to "network_adb",
        "zigbee_router_enabled" to "zigbee_router",
    )

    /**
     * Keys earlier builds wrote into backups and bundles that no current setting owns. A restore drops
     * them rather than refusing the whole backup, including automatic update preferences and their
     * old HA exposure flags. Applying any bundle must never resurrect a retired update owner.
     */
    val RETIRED_KEYS: Set<String> = setOf(
        LEGACY_ADDRESS_FAMILY_KEY,
        // Replaced by presence_mode at schema 18; that step reads it before it is dropped.
        LEGACY_AUTO_SLEEP_SOURCE_KEY,
        *LEGACY_CONTROLLER_KEYS.keys.toTypedArray(),
        "kiosk_companion_packages",
        "voice_state",
        "${HA_EXPOSE_PREFIX}voice_enabled",
        "${HA_EXPOSE_PREFIX}voice_state",
        "webview_auto_last_version",
        "dashboard_overscroll",
        // The camera image's exposure flag, whose entity went with the broker client.
        "${HA_EXPOSE_PREFIX}camera_enabled",
        // The Companion app's update notice: its dismissals and the last release it found.
        "update_ignored",
        "update_target_paneld",
        "update_target_companion",
    ) + setOf(
        "self_update",
        "update_channel",
        "companion_auto_update",
        "companion_update_channel",
        "webview_auto_update",
    ).let { keys -> keys + keys.map { "$HA_EXPOSE_PREFIX$it" } }

    /**
     * The panel's retired direct log sink. Bundles and backups drop them; the live store keeps an
     * older build's values only so the Panel Assistant hello can still advertise them
     * ([io.panelassistant.android.Config.legacyLogSink]).
     */
    val LEGACY_LOG_SINK_KEYS: Set<String> = setOf(
        "log_ship_enabled", "log_ship_system_enabled", "log_ship_host", "log_ship_port", "log_ship_protocol",
    )

    /**
     * State the removed broker client kept: the persisted Panel Assistant authority and discovery claim,
     * the update-entity lease, discovery bookkeeping and broker route memory. Every `mqtt_*` key goes too
     * ([isRetired]), the broker address and credentials among them. None of it is a setting any more, so
     * an upgrade deletes it and a restore or a write drops it rather than refusing the rest.
     */
    val RETIRED_STATE_KEYS: Set<String> = setOf(
        "panel_assistant_authority",
        "panel_assistant_mqtt_discovery",
        "panel_assistant_update_owner_seen_ms",
        "last_discovery_version",
        "device_local_legacy_aid_bridge_pending_v1",
        "device_local_mqtt_family_broker",
        "device_local_mqtt_family_ipv4",
        "device_local_mqtt_announcement_boundary_consumed",
    )

    /** The prefix every removed broker setting and its stored bookkeeping carry. */
    const val BROKER_PREFIX = "mqtt_"

    /** Whether [key] is retired: dropped from the live store, from bundles and backups, and from writes. */
    fun isRetired(key: String): Boolean = key in RETIRED_KEYS || isBrokerEra(key)

    /** Whether [key] is state only a broker-era (pre-1.0) install wrote. */
    fun isBrokerEra(key: String): Boolean = key in RETIRED_STATE_KEYS || key.startsWith(BROKER_PREFIX)

    /** The retired schema-5 key. Read only by migration, and never registered as a current setting. */
    const val LEGACY_SENSITIVITY_KEY = "auto_brightness_sensitivity"

    /** The sensitivity default that schema 5 and earlier stored, in that era's doubled-gain units. */
    const val LEGACY_NEUTRAL_SENSITIVITY = 50

    /**
     * Lowest live-store schema that can carry a schema-5 sensitivity choice worth preserving.
     *
     * Verified against release history rather than assumed: v0.9.4 shipped `SCHEMA = 1` with no
     * sensitivity setting at all, while v0.9.5-rc1 and v0.9.5 shipped `SCHEMA = 2` with the setting and
     * called `migrateLiveStore()` at startup. Any panel that has the setting has therefore booted 0.9.5
     * or later and been stamped with a schema marker of at least 2. A store still presenting the
     * schema-1 sentinel is either genuinely fresh or predates the setting, and in both cases has no
     * previous response to carry forward.
     */
    const val FIRST_SCHEMA_WITH_SENSITIVITY = 2

    const val NATIVE_KIOSK_KEY = "dashboard_native_kiosk"
    private const val MAX_PANEL_ID_INPUT_CHARS = 255
    private val HA_ILLUMINANCE_ENTITY = Regex("^sensor\\.[a-z0-9_]+$")

    private const val MAX_VOICE_WAKE_WORDS = 32

    /** `voice_wake_words`: a JSON array of wake-word ids with no duplicate. Which ids exist depends on the
     *  models the panel holds, which the listener checks as it arms; only the shape is checked here.
     *  Re-serializes to a canonical compact form so a stored value round-trips byte-identically. */
    private fun validateVoiceWakeWords(raw: String): Validation {
        val array = try {
            JSONArray(raw)
        } catch (e: JSONException) {
            return Validation.Bad("voice_wake_words: expected a JSON array of wake-word model ids")
        }
        if (array.length() > MAX_VOICE_WAKE_WORDS) {
            return Validation.Bad("voice_wake_words: at most $MAX_VOICE_WAKE_WORDS wake words")
        }
        val ids = ArrayList<String>(array.length())
        for (index in 0 until array.length()) {
            val entry = array.opt(index) as? String
                ?: return Validation.Bad("voice_wake_words: every entry must be a string")
            if (!WakeWordCatalog.ID.matches(entry)) {
                return Validation.Bad("voice_wake_words: \"$entry\" is not a wake-word id")
            }
            if (entry in ids) return Validation.Bad("voice_wake_words: duplicate wake word \"$entry\"")
            ids += entry
        }
        return Validation.Ok(JSONArray(ids).toString())
    }

    /** `voice_require_speech`: a JSON array of the wake words the speech check may hold, stored sorted. */
    private fun validateVoiceRequireSpeech(raw: String): Validation {
        val array = try {
            JSONArray(raw)
        } catch (e: JSONException) {
            return Validation.Bad("voice_require_speech: expected a JSON array of wake-word model ids")
        }
        val ids = sortedSetOf<String>()
        for (index in 0 until array.length()) {
            val entry = array.opt(index) as? String
            if (entry == null || entry !in SpeechGate.HOLDABLE) {
                return Validation.Bad("voice_require_speech: \"$entry\" is not one of ${SpeechGate.HOLDABLE.joinToString()}")
            }
            ids += entry
        }
        return Validation.Ok(JSONArray(ids).toString())
    }

    /** `voice_pipelines`: a JSON object mapping a wake-word id to a pipeline id (blank = the Home
     *  Assistant preferred pipeline). Re-serializes with sorted keys so the persisted value is stable
     *  regardless of the request's key order. */
    /** Epoch milliseconds, 0 off; a later time is cut to 7 days from now, as a browser's clock may run ahead. */
    internal fun validateWakeClipsUntil(raw: String, now: Long = System.currentTimeMillis()): Validation {
        val until = raw.toLongOrNull() ?: return Validation.Bad("voice_wake_clips_until: expected an integer")
        return Validation.Ok(if (until <= 0L) "0" else minOf(until, now + io.panelassistant.android.assist.WakeClips.MAX_WINDOW_MS).toString())
    }

    private fun validateVoicePipelines(raw: String): Validation {
        val obj = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return Validation.Bad("voice_pipelines: expected a JSON object of wake word to pipeline id")
        }
        val normalized = JSONObject()
        for (key in obj.keys().asSequence().sorted()) {
            if (!WakeWordCatalog.ID.matches(key)) {
                return Validation.Bad("voice_pipelines: \"$key\" is not a wake-word id")
            }
            val value = obj.opt(key) as? String
                ?: return Validation.Bad("voice_pipelines: $key: expected a string pipeline id")
            normalized.put(key, value)
        }
        return Validation.Ok(normalized.toString())
    }

    /** `gesture_overrides`: a JSON object of trigger to action, both from the shared gesture contract.
     *  Re-serialized in the contract's trigger order, so the stored value is stable. */
    private fun validateGestureOverrides(raw: String): Validation {
        val obj = try {
            JSONObject(raw)
        } catch (e: JSONException) {
            return Validation.Bad("gesture_overrides: expected a JSON object of gesture to action")
        }
        for (key in obj.keys()) {
            if (key !in PanelGestures.TRIGGERS) return Validation.Bad("gesture_overrides: \"$key\" is not a gesture")
            val value = obj.opt(key) as? String
            if (value == null || !PanelGestures.supported(value)) {
                return Validation.Bad("gesture_overrides: $key: not an action this panel knows")
            }
        }
        return Validation.Ok(PanelGestures.toJson(PanelGestures.fromJson(raw)))
    }

    // Closed value sets: the stable wire code beside the label the stored setting has always used. Declared ahead of SPECS, which reads them during initialisation.
    const val PRESENCE_MODE_KEY = io.panelassistant.android.PresenceMode.KEY
    const val LEGACY_AUTO_SLEEP_SOURCE_KEY = "auto_sleep_source"
    val PRESENCE_OPTIONS = listOf(
        ChannelOption("automatic", "Automatic"),
        ChannelOption("home_assistant", "Home Assistant device"),
        ChannelOption("manual", "Manual"),
        ChannelOption("hybrid", "Hybrid"),
        ChannelOption("off", "Off"),
    )
    val NAVBAR_OPTIONS = listOf(
        ChannelOption("off", "Off"),
        ChannelOption("always_on", "Always on"),
        ChannelOption("swipe_reveal", "Swipe reveal"),
        ChannelOption("native", "Native"),
    )
    val CPU_GOVERNOR_OPTIONS = listOf(
        ChannelOption("performance", "Performance"),
        ChannelOption("efficiency", "Efficiency"),
        ChannelOption("auto", "Auto"),
    )
    // The codes are the `theme_policy` tokens renderer status already sends Panel Assistant.
    val DASHBOARD_THEME_OPTIONS = listOf(
        ChannelOption("follow", DashboardTheme.FOLLOW),
        ChannelOption("dark", DashboardTheme.DARK),
        ChannelOption("light", DashboardTheme.LIGHT),
        ChannelOption("ambient", DashboardTheme.AMBIENT),
    )

    val SPECS: List<SettingSpec> = listOf(
        // ---- Identity ----------------------------------------------------------------------------
        SettingSpec(
            key = "panel_id", type = SettingType.STRING, group = "Identity",
            tier = Tier.BASIC, summary = "Stable id used in this panel's entity IDs.",
            label = "Panel ID", default = "", scope = Scope.IDENTITY,
            help = "Stable id used in entity IDs (lowercase, digits, underscores; 63 characters maximum).",
            validate = { raw ->
                if (raw.length > MAX_PANEL_ID_INPUT_CHARS) {
                    Validation.Bad("panel_id: must be at most $MAX_PANEL_ID_CHARS characters")
                } else {
                    val slug = panelIdSlug(raw)
                    if (slug.isEmpty()) Validation.Bad("panel_id: must contain a letter or digit")
                    else if (slug.length > MAX_PANEL_ID_CHARS) {
                        Validation.Bad("panel_id: must be at most $MAX_PANEL_ID_CHARS characters")
                    } else Validation.Ok(slug)
                }
            },
        ),
        SettingSpec(
            key = "friendly_name", type = SettingType.STRING, group = "Identity",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Name Home Assistant shows for this panel.",
            label = "Friendly name", default = "", scope = Scope.IDENTITY,
            maxChars = 128,
        ),
        SettingSpec(
            key = "manufacturer", type = SettingType.STRING, group = "Identity",
            tier = Tier.ADVANCED, summary = "Override the manufacturer on the Home Assistant device card.",
            label = "Manufacturer", default = "", scope = Scope.DEVICE,
            maxChars = 128,
            help = "HA device-card manufacturer override (blank = profile/auto).",
        ),
        SettingSpec(
            key = "model", type = SettingType.STRING, group = "Identity",
            tier = Tier.ADVANCED, summary = "Override the model on the Home Assistant device card.",
            label = "Model", default = "", scope = Scope.DEVICE,
            maxChars = 128,
            help = "HA device-card model override (blank = profile/auto).",
        ),

        // LAST in the Identity card on purpose: this is the group's only
        // picker, and a select does not share the text fields' column metrics — mid-card it broke the
        // column line, so it sits at the card's edge where the difference reads as intentional. The
        // columns themselves are deliberately left alone for now; only the order changed.
        SettingSpec(
            key = "ha_area", type = SettingType.STRING, group = "Identity",
            tier = Tier.BASIC, summary = "Home Assistant area this panel belongs to.",
            label = "Area in Home Assistant", default = "", picker = "ha_area", scope = Scope.DEVICE,
            // liveApply with a no-op dispatcher on purpose: this key needs NO runtime rebuild (the HA
            // write-back is a post-commit server side effect) — but as
            // a non-live key it dragged a FULL network reconfigure behind every wizard dashboard answer,
            // and the HTTP server blip failed the user's next request on hardware.
            liveApply = true,
            maxChars = 128,
            validate = { Validation.Ok(normalizedHaAreaName(it)) },
            help = "Where this panel lives, by Home Assistant area name. This can only be changed in " +
                "Panel Assistant if your HA user has admin permissions, otherwise change it on your device in HA.",
        ),
        SettingSpec(
            key = ADDRESS_FAMILY_KEY, type = SettingType.ENUM, group = "Dashboard",
            tier = Tier.ADVANCED, summary = "Use IPv4, IPv6 or both to reach Home Assistant.",
            label = "Home Assistant WebSocket address family", default = DEFAULT_ADDRESS_FAMILY,
            scope = Scope.DEVICE,
            options = listOf(DEFAULT_ADDRESS_FAMILY, "Prefer IPv4", "Force IPv4"),
            help = "Applies to the panel's Home Assistant WebSocket connections; plain HTTPS reads " +
                "always try every published address. Automatic learns a working route and falls back between IPv6 and IPv4. Prefer IPv4 keeps IPv6 as a " +
                "fallback; Force IPv4 rejects endpoints with no IPv4 address.",
        ),

        SettingSpec(
            key = HA_TIME_SYNC_KEY, type = SettingType.BOOL, group = "System",
            tier = Tier.BASIC, summary = "Keep this panel's clock and timezone aligned with Home Assistant.",
            label = "Use Home Assistant time and timezone", default = "true", scope = Scope.DEVICE,
            liveApply = true,
            help = "Check Home Assistant's time over the existing connection every five minutes. " +
                "Apply time and timezone changes where Android permissions or existing root access allow them. " +
                "Failures are logged; a large remaining clock error or timezone mismatch shows a warning. " +
                "Android's automatic time settings and any configured NTP server are kept. " +
                "Turn this off to leave timekeeping to Android. A clock that prevents a secure connection may need manual correction.",
        ),

        SettingSpec(
            key = STOP_FIRMWARE_LOG_RECORDER_KEY, type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Reduces wear on the panel's storage.",
            label = "Stop the firmware's log recorder", default = "true", scope = Scope.DEVICE,
            liveApply = true,
            help = "This panel's firmware saves Android's logs to its storage all the time, which wears the storage out sooner. " +
                "Panel Assistant stops it at every start. Panel Assistant's own logs are not affected.\n\n" +
                "**Turn this off** only if you need the firmware's log files. The recorder then starts again straight away.",
            availableWhen = { it.hasFirmwareLogRecorder },
        ),

        // ---- Behaviour ---------------------------------------------------------------------------
        SettingSpec(
            key = PRESENCE_MODE_KEY, type = SettingType.ENUM, group = "Behaviour",
            tier = Tier.BASIC, summary = "How the panel tells that someone is nearby.",
            label = "Presence", default = PRESENCE_OPTIONS.first().code, scope = Scope.DEVICE,
            liveApply = true, options = PRESENCE_OPTIONS.map { it.code },
            // Every proximity mode needs a sensor. Whether it reports distance is only known after its first
            // readings, so a restore or a fresh install must not refuse Automatic for that; a near/far sensor
            // in Automatic or Hybrid simply keeps its setup or profile calibration, as Manual does.
            optionRequires = mapOf(
                "automatic" to { caps: Capabilities -> caps.hasProximity },
                "hybrid" to { caps: Capabilities -> caps.hasProximity },
                "manual" to { caps: Capabilities -> caps.hasProximity },
            ),
            derivedDefault = ::presenceModeDefault,
            help = "How the panel knows someone is nearby. Touching the screen always counts as someone being there.\n\n" +
                "- **Automatic** learns the proximity sensor from your touches.\n" +
                "- **Home Assistant device** uses presence devices in the panel's Home Assistant area. With no usable device it falls back to the touch delay.\n" +
                "- **Manual** uses the readings you record with the calibration wizard.\n" +
                "- **Hybrid** starts from the wizard readings and keeps learning from touches.\n" +
                "- **Off** uses no presence; auto-sleep turns the screen off after the touch delay.",
            ha = haEntity("select", "presence") {
                options(PRESENCE_OPTIONS)
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "auto_sleep_touch_delay_seconds", type = SettingType.INT, group = "Behaviour",
            tier = Tier.BASIC, summary = "Seconds without a touch before the screen goes off.",
            label = "Touch inactivity delay (seconds)", default = "30", min = 5.0, max = 86_400.0,
            step = 1.0, scope = Scope.DEVICE,
            liveApply = true,
            help = "When Presence is Off, or Home Assistant device has no usable device, switch the screen fully off after this many seconds without a touch.",
        ).let { spec ->
            spec.copy(ha = haEntity("number", "auto_sleep_touch_delay") {
                range(spec.intRange.first, spec.intRange.last, 1)
                unit("s")
                entityCategory("config")
            })
        },
        SettingSpec(
            key = "auto_sleep", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.BASIC, summary = "Turn the screen off when nobody is around or after inactivity.",
            label = "Auto-sleep", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "Switch the screen off after the selected presence mode’s learned delay or the chosen touch inactivity delay. Manual screen control remains separate.",
            ha = haEntity("switch", "auto_sleep") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "navbar_mode", type = SettingType.ENUM, group = "Behaviour",
            tier = Tier.BASIC, summary = "Show a soft navigation bar on panels without a native one.",
            label = "Navbar mode", default = "Off",
            liveApply = true,
            options = NAVBAR_OPTIONS.map { it.label },
            // Native is offered only where the firmware draws its own bar. Everywhere else it would be
            // a way to end up with no navigation at all, so it is withheld rather than merely discouraged.
            optionRequires = mapOf("Native" to { caps: Capabilities -> caps.hasNativeNavbar }),
            derivedDefault = ::navbarModeDefault,
            help = "Soft on-screen navigation bar for panels with no native navbar. **Native** leaves navigation to the panel's own Android bar and draws nothing.\n\nHiding the Android system bars, from the built-in renderer's fullscreen setting or the Android dashboard lock, still hides a native bar.",
            ha = haEntity("select", "navbar") {
                options(NAVBAR_OPTIONS)
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "wake_on_wave", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.BASIC, summary = "Wave a hand near the panel to wake it.",
            label = "Wake on wave", default = "false", scope = Scope.PORTABLE,
            liveApply = true,
            help = "Wake after a calibrated clear-to-near-to-clear wave. Set up proximity on the panel.",
            availableWhen = { it.hasProximity },
            ha = haEntity("switch", "wake_on_wave") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "room_lights_presence", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.BASIC, summary = "Keep the screen on while a light in this room is on.",
            label = "Room lights count as presence", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "While Auto-sleep is on, a counted light that is on counts as someone being there, in every Presence mode. A counted light turning on wakes the screen; when every counted light is off and nothing else sees anyone, the screen goes off, but not within the touch delay of the last touch. Counted lights are the lights in this panel’s Area, or the lights you choose. Has no effect while Auto-sleep is off.",
            ha = haEntity("switch", "room_lights_presence") {
                entityCategory("config")
            },
        ),
        // This panel's own gesture choices, over the map Panel Assistant gives every panel. Each entry is a
        // trigger and action of the shared gesture contract; a trigger left out follows All panels.
        SettingSpec(
            key = PanelGestures.OVERRIDES_KEY, type = SettingType.STRING, group = "Gestures",
            picker = PanelGestures.OVERRIDES_KEY,
            tier = Tier.BASIC, summary = "Gestures that do something different on this panel.",
            label = "Gestures on this panel", default = "{}", scope = Scope.DEVICE,
            maxChars = 4_096,
            help = "A gesture set here does this panel's own action. Every other gesture does what All panels says in Panel Assistant.",
            validate = ::validateGestureOverrides,
        ),
        SettingSpec(
            key = "kiosk_lock", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.ADVANCED, summary = "Root only. Bring the dashboard back when another app opens.",
            label = "Lock Android to dashboard", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            // networkAdb is the existing live direct-su observation, not helper readiness. Kiosk
            // needs that route plus profile eligibility for ON; OFF must always permit cleanup.
            valueRequires = { value, caps -> value != "true" || (caps.appCanSu && caps.networkAdb) },
            help = "Root-only casual-use lock. Hides Android system bars and returns to the selected dashboard within about 3 seconds when another app or Recents opens. It does not hide Home Assistant navigation.\n\nRelease it:\n\n- here, or from Home Assistant\n- through adb\n- with 7 rapid top-left taps\n- during the 60-second unlocked window after reboot",
            ha = haEntity("switch", "kiosk_lock") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "watchdog_enabled", type = SettingType.BOOL, group = "Behaviour",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "Relaunch the dashboard app if it dies or stays backgrounded.",
            label = "App watchdog", default = "false", scope = Scope.PORTABLE,
            liveApply = true,
        ),
        SettingSpec(
            key = "touch_sound", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.BASIC, summary = "Play the system tap sound.",
            label = "Touch sound", default = "true", scope = Scope.PORTABLE,
            liveApply = true,
            ha = haEntity("switch", "touch_sound") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "silence_boot_chime", type = SettingType.BOOL, group = "Behaviour",
            tier = Tier.BASIC, summary = "Mute the firmware start-up chime.",
            label = "Silence boot chime", default = DEFAULT_SILENCE_BOOT_CHIME.toString(), scope = Scope.DEVICE,
            liveApply = true,
            // volume_ring_speaker is not a public System setting. Neither WRITE_SETTINGS nor a
            // WRITE_SECURE_SETTINGS grant lets a normal APK write it; the helper or su must do so.
            availableWhen = { it.canControlBootChime },
        ),
        // ---- Display -----------------------------------------------------------------------------
        SettingSpec(
            key = "dark_mode", type = SettingType.BOOL, group = "Display",
            renderer = RendererApply.RELOAD_BEFORE_ANDROID_10,
            tier = Tier.BASIC, summary = "Dark theme for Panel Assistant's own screens and the dashboard default.",
            label = "Dark mode", default = "true", scope = Scope.PORTABLE,
            help = "Themes Panel Assistant's own screens and sets the dashboard's default colour scheme on panels without a system dark-mode setting (Android 9 and older).\n\nA theme picked inside Home Assistant overrides the dashboard default; this web UI always follows the viewing browser's own preference.",
            // Panels with a native system dark/light control (Android 10+) follow the OS setting for
            // everything, so the toggle is hidden there.
            availableWhen = { !it.hasSystemDarkMode },
        ),
        SettingSpec(
            key = "auto_brightness_ha_entity", type = SettingType.STRING, group = "Display",
            tier = Tier.ADVANCED, summary = "Use a Home Assistant light sensor instead of the panel's.",
            label = "Ambient light source", default = "", picker = "ha_illuminance", scope = Scope.DEVICE,
            liveApply = true,
            maxChars = 255,
            help = "Blank uses the panel light sensor. Select a Home Assistant illuminance sensor when the panel has no suitable sensor.",
            validate = { raw ->
                when {
                    raw.isBlank() -> Validation.Ok("")
                    HA_ILLUMINANCE_ENTITY.matches(raw) -> Validation.Ok(raw)
                    else -> Validation.Bad(
                        "auto_brightness_ha_entity: expected a sensor entity id such as sensor.room_illuminance",
                    )
                }
            },
        ),
        SettingSpec(
            key = PANEL_NOTIFICATIONS_KEY, type = SettingType.BOOL, group = "System",
            renderer = RendererApply.LIVE,
            tier = Tier.ADVANCED, summary = "Show and play panel notification alerts.",
            label = "Panel notifications", default = "false", scope = Scope.DEVICE,
            help = "Show notifications over the dashboard and allow alert sounds. Dismiss messages from Home Assistant's Notifications list.",
        ),
        SettingSpec(
            key = "dashboard_network_warning", type = SettingType.BOOL, group = "System",
            renderer = RendererApply.LIVE,
            tier = Tier.ADVANCED, summary = "Warn on the dashboard when the network drops.",
            label = "Show network warning on dashboard", default = "true", scope = Scope.DEVICE,
            help = "Show the network connection warning on this panel's dashboard. Network checks and status remain available when this is off.",
        ),
        SettingSpec(
            key = "auto_brightness", type = SettingType.BOOL, group = "Display",
            tier = Tier.BASIC, summary = "Let the panel set the backlight from ambient light.",
            label = "Auto-brightness", default = "false", scope = Scope.PORTABLE,
            liveApply = true,
            help = "On-panel engine maps a lux stream to the backlight (off = HA drives the screen).",
            ha = haEntity("switch", "auto_brightness") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "auto_brightness_minimum_percent", type = SettingType.INT, group = "Display",
            tier = Tier.ADVANCED, summary = "Lowest level auto-brightness will choose.",
            label = "Minimum level",
            default = MINIMUM_AUTOMATIC_PERCENT.toString(),
            min = MINIMUM_AUTOMATIC_PERCENT.toDouble(),
            max = MAX_AUTOMATIC_MINIMUM_PERCENT.toDouble(),
            step = 1.0,
            liveApply = true,
            scope = Scope.DEVICE,
            help = "Lowest automatic screen level as a percentage. Proposals scale between the minimum and maximum; manual brightness can still go lower.",
        ),
        SettingSpec(
            key = "auto_brightness_maximum_percent", type = SettingType.INT, group = "Display",
            tier = Tier.ADVANCED, summary = "Highest level auto-brightness will choose.",
            label = "Maximum level", default = "100",
            min = (MINIMUM_AUTOMATIC_PERCENT + 1).toDouble(), max = 100.0, step = 1.0,
            liveApply = true,
            scope = Scope.DEVICE,
            help = "Highest automatic screen level as a percentage. Proposals scale between the minimum and maximum; manual brightness can still go higher.",
        ).percentageChannel(),
        SettingSpec(
            key = RESPONSE_PERCENT_KEY, type = SettingType.INT, group = "Display",
            tier = Tier.ADVANCED, summary = "How strongly the screen follows a real change in room light.",
            label = "Sensitivity", default = "50", min = 0.0, max = 100.0, step = 1.0,
            liveApply = true,
            scope = Scope.DEVICE,
            help = "How much of the difference from the learned ambient-light pattern is applied to the screen, once the engine has decided a change is real.\n\n- Lower values keep the screen closer to its learned daily pattern.\n- While the pattern is still being learned the screen follows the measured light directly.",
        ),

        SettingSpec(
            key = "cpu_governor", type = SettingType.ENUM, group = "System",
            tier = Tier.ADVANCED, summary = "CPU scaling profile until the next reboot.",
            label = "CPU profile", default = "Auto", scope = Scope.DEVICE,
            liveApply = true,
            // Mirrors CpuController.TIERS (kept literal — this package is pure/Android-free).
            options = CPU_GOVERNOR_OPTIONS.map { it.label },
            help = "Live CPU scaling profile until reboot; Auto = the SoC's dynamic governor.",
            transient = true,
            availableWhen = { it.cpuGovernors },
            ha = haEntity("select", "cpu_governor") {
                options(CPU_GOVERNOR_OPTIONS)
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "bluetooth_proxy", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Let Home Assistant hear and connect to nearby Bluetooth devices.",
            label = "Bluetooth proxy", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            availableWhen = { it.hasBluetoothLe },
            ha = haEntity("switch", "bluetooth_proxy") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "zigbee_router", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Use the on-board Zigbee radio as a router.",
            label = "Zigbee router", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            availableWhen = { it.zigbeePresent },
        ),
        SettingSpec(
            key = ZIGBEE_SUPERVISION_KEY, type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED,
            summary = "Replace the firmware's Zigbee keep-alive loop with Panel Assistant's helper.",
            label = "Supervise Zigbee gateway", default = "false", scope = Scope.DEVICE,
            help = "Off by default. Pauses the vendor firmware's shell keep-alive loop while the Zigbee router is on, and supervises the local Zigbee broker and gateway from Panel Assistant's helper instead.\n\nNo vendor files are changed. Turning this off or removing Panel Assistant resumes the firmware's own keep-alive loop; turning the Zigbee router off stops both supervision and the gateway.",
            liveApply = true,
            availableWhen = { it.zigbeeSupervision },
        ),
        SettingSpec(
            key = "prevent_idle_dim", type = SettingType.BOOL, group = "Behaviour",
            renderer = RendererApply.LIVE,
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Stop the vendor firmware dimming the backlight at screen-off.",
            label = "Prevent idle dim", default = "true", scope = Scope.PORTABLE,
            liveApply = true,
        ),
        SettingSpec(
            key = "keep_awake", type = SettingType.BOOL, group = "Behaviour",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "Keep network and services running while the screen is off.",
            label = "Keep panel responsive", default = "true", scope = Scope.PORTABLE,
        ),
        // Camera is off by default and offered where the device profile declares a camera or Android
        // enumerates one. Only the master switch reaches Home Assistant; the three caps stay local
        // because they bound what a stream URL may ask for rather than being things to operate.
        SettingSpec(
            key = "camera_enabled", type = SettingType.BOOL, group = "Camera",
            tier = Tier.BASIC, summary = "Stream the panel camera over RTSP, with room sound where available.",
            label = "Camera", default = "false", scope = Scope.DEVICE,
            // The Configure page turns RTSP into a link; Home Assistant provides JPEG snapshots. The text is
            // written so it still reads correctly where those links are not rendered.
            help = "Off by default. Serves RTSP video, with room sound where a microphone is available and allowed. " +
                "Home Assistant takes its still pictures from the same video. The camera opens only when " +
                "something asks for it, and the panel shows a red light while it is open. A Home Assistant page on " +
                "this panel, such as a video call, may also use the camera while nothing is streaming from it.",
            availableWhen = { it.hasCamera },
        ),
        SettingSpec(
            key = "camera_resolution", type = SettingType.ENUM, group = "Camera",
            tier = Tier.BASIC, summary = "Default stream resolution; a stream URL can override it.",
            label = "Resolution", default = "720p", scope = Scope.DEVICE,
            options = listOf("480p", "720p", "1080p"),
            help = "What a stream gets when its URL does not ask for something else. A stream URL can " +
                "override it with ?res=, in either direction.",
            availableWhen = { it.hasCamera },
        ),
        SettingSpec(
            key = "camera_fps", type = SettingType.INT, group = "Camera",
            tier = Tier.ADVANCED, summary = "Default frame rate; a stream URL can override it.",
            label = "Frame rate", default = "15", min = 1.0, max = 30.0, step = 1.0,
            scope = Scope.DEVICE,
            help = "What a stream gets when its URL does not ask for something else. A stream URL can " +
                "override it with ?fps=, in either direction.",
            availableWhen = { it.hasCamera },
        ),
        SettingSpec(
            key = "camera_kbps", type = SettingType.INT, group = "Camera",
            tier = Tier.ADVANCED, summary = "Default bitrate; a stream URL can override it.",
            // Below this, H.264 at any size is not a picture.
            label = "Bitrate (kbps)", default = "2000", min = 250.0, max = 8000.0, step = 250.0,
            scope = Scope.DEVICE,
            help = "What a stream gets when its URL does not ask for something else. A stream URL can " +
                "override it with ?kbps=, in either direction.",
            availableWhen = { it.hasCamera },
        ),
        SettingSpec(
            key = "camera_exposure", type = SettingType.FLOAT, group = "Camera",
            tier = Tier.ADVANCED, summary = "Exposure bias in stops. 0 leaves auto exposure alone.",
            // Half a stop, not a third. The sensor counts in thirds, but the browser applies this step
            // as a validity grid from `min`, and a third-stop grid starting at -2 does not contain 0 —
            // so the documented default, and +/-1 and +/-2, were all rejected before the form could save.
            // Halves keep every offered value on the grid; the panel rounds each to the sensor's own step.
            label = "Exposure", default = "0", min = -2.0, max = 2.0, step = 0.5,
            scope = Scope.DEVICE,
            help = "Exposure bias in stops, for a camera that reads a room darker or brighter than it " +
                "looks. 0 leaves the camera's own automatic exposure alone; the panel clamps this to " +
                "whatever range the sensor actually supports.",
            availableWhen = { it.hasCamera },
        ),

        // ---- Dashboard ---------------------------------------------------------------------------
        // Which app renders the dashboard + how the built-in renderer connects to HA.
        SettingSpec(
            key = "dashboard_package", type = SettingType.STRING, group = "Dashboard",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "App that shows the dashboard. Blank uses the built-in renderer.",
            label = "Dashboard app", default = "", picker = "renderer", scope = Scope.DEVICE,
            maxChars = 255,
            validate = { value ->
                if (AndroidInput.isDashboardTarget(value)) Validation.Ok(value)
                else Validation.Bad("dashboard_package: expected blank, builtin, or an Android package name")
            },
        ),
        SettingSpec(
            key = "dashboard_entity_learning", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.BASIC, summary = "Only stream the entities this dashboard uses.",
            label = "Entity filtering", default = "false", scope = Scope.PORTABLE,
            help = "Built-in renderer: limit Home Assistant's state stream to dashboard-used entities and learn runtime dependencies. Manage sources and pins in Entities.",
        ),
        SettingSpec(
            key = "home_dashboard", type = SettingType.STRING, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.BASIC, summary = "Dashboard opened on reload and idle return.",
            label = "Home dashboard", default = "", picker = "ha_dashboard", scope = Scope.DEVICE,
            liveApply = true,
            maxChars = 255,
            help = "Dashboard used by reload and idle return.\n\n- **Auto** lets Home Assistant choose.\n- **Custom** accepts a specific view, e.g. `/dashboard-name/tab-name`.",
            validate = { raw ->
                // Blank and bare-root spellings mean "follow the account default" and name no dashboard,
                // so they carry nothing to check. Everything else is canonicalized through the SAME rule
                // the renderer admits routes with, which is the point: a path the form accepts can no
                // longer be one the renderer silently discards as malformed. Whether the dashboard
                // exists is deliberately NOT decided here — the account's list is a runtime fact, the
                // catalogue may be unreachable, and a dashboard may be created after the panel is set
                // up. That case is a visible warning in both pickers, not a rejected save.
                // Every spelling of "follow the account default" is stored as the blank sentinel. `/`,
                // `//` and a bare root with only a query or fragment all mean Auto to the renderer, but
                // stored verbatim they are absent from the dashboard list, so both pickers would reopen
                // in Custom showing a path the panel is not actually using.
                if (DashboardPath.followsAccountDefault(raw)) Validation.Ok("")
                else DashboardPath.canonical(raw, preserveRoute = true)?.let { path ->
                    if (path.length <= 255) Validation.Ok(path)
                    else Validation.Bad("home_dashboard: must be at most 255 characters")
                }
                    ?: Validation.Bad(
                        "home_dashboard: expected a dashboard path on this Home Assistant, " +
                            "e.g. /lovelace or /dashboard-name/tab-name",
                    )
            },
        ),
        SettingSpec(
            key = "dashboard_theme", type = SettingType.ENUM, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.BASIC, summary = "Who picks light or dark: Home Assistant, this panel or the room.",
            label = "Dashboard theme", default = DashboardTheme.DEFAULT,
            options = DashboardTheme.OPTIONS, aliases = DashboardTheme.ALIASES,
            scope = Scope.PORTABLE,
            liveApply = true,
            help = "Built-in renderer only.\n\n- **Follow Home Assistant** leaves the dashboard's light/dark choice to Home Assistant. When Home Assistant is set to Auto, it uses this panel's own preference: the Android system theme on Android 10 and later, or the Dark mode setting on Android 9 and older. It does not copy the theme from another browser.\n- **Dark** and **Light** choose it on this panel, even when this panel's Home Assistant user has Light or Dark saved in its profile; that saved choice is left unchanged.\n- **Ambient** chooses Dark or Light from the room's light as the auto-brightness model sees it, and changes only after the room has stayed darker or lighter for a minute; it needs Auto-brightness on, and follows Home Assistant until it has a reading.\n\nA named Home Assistant theme with only one mode still decides on its own. Returning to Follow Home Assistant hands the choice back exactly as it was found.",
            ha = haEntity("select", "dashboard_theme") {
                options(DASHBOARD_THEME_OPTIONS)
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "dashboard_fullscreen", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.LIVE,
            tier = Tier.ADVANCED, summary = "Hide Android's status and navigation bars behind the dashboard.",
            label = "Hide Android system bars", default = "true", scope = Scope.PORTABLE,
            availableWhen = { it.hasNativeNavbar || it.hasAndroidStatusBar },
            liveApply = true,
            help = "Built-in renderer only. Hides Android's status and navigation bars while the dashboard is in front; swipe from an edge to reveal them temporarily.\n\nIt does not lock the panel or hide Home Assistant navigation.",
            ha = haEntity("switch", "dashboard_fullscreen") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "dashboard_native_kiosk", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.LIVE,
            tier = Tier.ADVANCED, summary = "Ask Home Assistant to hide its own navigation.",
            label = "Hide Home Assistant navigation (native)", default = "false", scope = Scope.PORTABLE,
            help = "Built-in renderer only. After Home Assistant 2026.4.2+ connects, asks its native frontend to hide its navigation.\n\nOff by default; an unsupported or failed request leaves the dashboard unchanged. It does not lock Android or inject CSS into the dashboard.",
        ),
        SettingSpec(
            key = "dashboard_idle_return_min", type = SettingType.INT, group = "Dashboard",
            renderer = RendererApply.LIVE,
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Minutes idle before returning home. 0 turns it off.",
            label = "Idle return to home (min)", default = "0", min = 0.0, max = 1440.0,
            scope = Scope.PORTABLE,
            liveApply = true,
        ).let { spec ->
            spec.copy(ha = haEntity("number", "dashboard_idle_return") {
                range(spec.intRange.first, spec.intRange.last, 1)
                unit("min")
                entityCategory("config")
            })
        },
        SettingSpec(
            key = "ha_url", type = SettingType.STRING, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.BASIC, summary = "Address of your Home Assistant server.",
            label = "Home Assistant URL", default = "", scope = Scope.PORTABLE,
            maxChars = 2_048,
            help = "Built-in renderer: Home Assistant base URL, e.g. http://homeassistant.local:8123. Blank disables it.",
            validate = { raw ->
                if (raw.isBlank()) Validation.Ok("")
                else normalizeHttpOriginUrl(raw)?.let(Validation::Ok)
                    ?: Validation.Bad("ha_url: enter a complete address such as http://homeassistant.local:8123, without a user name, password or anything after a ? or #")
            },
        ),
        SettingSpec(
            key = "ha_token", type = SettingType.PASSWORD, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.ADVANCED, summary = "Fallback token when browser sign-in is not possible.",
            label = "Long-lived access token", default = "", scope = Scope.DEVICE,
            secret = true,
            help = "Use browser sign-in when possible. This fallback can be created in your Home Assistant user profile.",
        ),
        SettingSpec(
            key = "ha_refresh_token", type = SettingType.PASSWORD, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.ADVANCED,
            label = "HA refresh token", default = "", scope = Scope.DEVICE, secret = true, hidden = true,
            help = "Internal token state retained for API/config import compatibility. Borrowed Companion and Panel Assistant-issued OAuth logins manage it automatically.",
        ),
        SettingSpec(
            key = "ha_token_expiry", type = SettingType.LONG, group = "Dashboard",
            tier = Tier.ADVANCED,
            label = "HA access-token expiry", default = "0", scope = Scope.DEVICE, secret = true, hidden = true,
            min = 0.0,
            help = "Internal OAuth access-token expiry retained with its matching access and refresh tokens during private backup and restore.",
        ),
        SettingSpec(
            key = "ha_client_id", type = SettingType.STRING, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.ADVANCED,
            label = "HA OAuth client_id", default = "", scope = Scope.DEVICE, hidden = true,
            maxChars = 2_048,
            help = "Internal token provenance retained for API/config import compatibility. Borrowed Companion tokens use the Android Companion client; Panel Assistant browser sign-ins use the panel HTTP origin. Not a user preference.",
        ),
        SettingSpec(
            key = "ha_trusted_certificates", type = SettingType.STRING, group = "Dashboard",
            renderer = RendererApply.READMIT,
            tier = Tier.ADVANCED,
            label = "Home Assistant certificate", default = "", scope = Scope.DEVICE, hidden = true,
            maxChars = 16 * 1024,
            help = "The certificate Home Assistant serves, delivered by Panel Assistant. The panel trusts it for the Home Assistant address only, and only when Android's own certificate store does not.",
            // Stored re-encoded from the parsed certificates, so nothing but certificates (never a key) is kept,
            // and held to the same bound after re-encoding so a stored value always validates again.
            validate = { raw ->
                val certificates = io.panelassistant.android.security.HaServerTrust.parsePem(raw)
                val stored = io.panelassistant.android.security.HaServerTrust.toPem(certificates)
                when {
                    raw.isBlank() -> Validation.Ok("")
                    certificates.isEmpty() -> Validation.Bad("ha_trusted_certificates: expected one or more PEM certificates")
                    stored.length > 16 * 1024 -> Validation.Bad("ha_trusted_certificates: must be at most ${16 * 1024} characters")
                    else -> Validation.Ok(stored)
                }
            },
        ),
        SettingSpec(
            key = "dashboard_entity_overrides", type = SettingType.STRING, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.ADVANCED,
            label = "Entity filter overrides", default = "", scope = Scope.DEVICE, hidden = true,
            // Explicit pins/exclusions may legitimately cover a large installation. This remains
            // bounded by the config/import envelope, but must not inherit the ordinary text limit.
            maxChars = 1_048_576,
            help = "Backup-only storage for explicit entity pins and forced exclusions managed on the Entities tab.",
        ),
        SettingSpec(
            key = "dashboard_entity_learning_applied", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.ADVANCED,
            label = "Apply learned entity filter", default = "false", scope = Scope.DEVICE, hidden = true,
            help = "Backup-safe activation latch. Set after a safe empty-install bootstrap or an explicit apply from the Entities API or tab.",
        ),
        SettingSpec(
            key = "dashboard_entity_auto_static", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.ADVANCED,
            label = "Auto-subscribe dashboard references", default = "true", scope = Scope.PORTABLE, hidden = true,
            help = "Entities found by parsing dashboard configuration may be added automatically. Evidence remains visible when disabled.",
        ),
        SettingSpec(
            key = "dashboard_entity_auto_runtime", type = SettingType.BOOL, group = "Dashboard",
            renderer = RendererApply.REBUILD,
            tier = Tier.ADVANCED,
            label = "Auto-subscribe runtime accesses", default = "true", scope = Scope.PORTABLE, hidden = true,
            help = "Missing entities read through hass.states may be added automatically. Evidence remains visible when disabled.",
        ),
        SettingSpec(
            key = "dashboard_microphone", type = SettingType.BOOL, group = "Dashboard",
            tier = Tier.ADVANCED, summary = "Let dashboard cards that listen, like intercoms, use the microphone.",
            label = "Dashboard microphone", default = "true", scope = Scope.DEVICE,
            help = "Lets the Home Assistant dashboard on this panel record from the microphone, so cards that listen, such as intercoms, work as they do in a browser. Only Home Assistant's own pages are allowed, never another site a dashboard links to or embeds. The wake word pauses while a page records and resumes when it stops.\n\nWhile the panel's voice assistant is on, the dashboard's Assist button uses it instead, on any address. Dashboard pages can record only on a secure address (HTTPS). Turn this off to keep dashboard pages from recording.",
            availableWhen = { it.microphone.offered },
        ),
        // Last in the group on purpose where display sizing exists: the display-density control is the
        // preferred way to size a dashboard, so this app-level zoom sits below the connection settings
        // users should actually set. Without root or the helper there is no density control, and zoom is
        // the only sizing lever, so it is promoted into that place with help that says so.
        SettingSpec(
            key = "dashboard_zoom", type = SettingType.INT, group = "Dashboard",
            renderer = RendererApply.RELOAD,
            tier = Tier.ADVANCED, summary = "Browser zoom for the dashboard.",
            label = "Zoom (%)", default = "100", min = 50.0, max = 300.0, step = 1.0,
            scope = Scope.DEVICE,
            help = "Browser zoom.",
            promoteWhen = { !it.canSetDisplay },
            promotedHelp = "How you size the dashboard on this panel, which cannot change its display density. " +
                "Lower it to fit more on screen; raise it to enlarge.",
        ).percentageChannel(),

        // ---- System ------------------------------------------------------------------------------
        SettingSpec(
            key = "ui_language", type = SettingType.ENUM, group = "System",
            tier = Tier.BASIC, summary = "Language of Panel Assistant's own interface.",
            label = "Interface language", default = DEFAULT_UI_LANGUAGE,
            scope = Scope.DEVICE,
            options = UI_LANGUAGES,
            help = "Language used by Panel Assistant's own interface.\n\n**Automatic** uses an explicit page override first. Configure setting labels and help can then follow the connected Home Assistant user's language; browser, device and English are the remaining fallbacks.",
        ),
        SettingSpec(
            key = "launcher_package", type = SettingType.STRING, group = "System",
            tier = Tier.ADVANCED, summary = "App the Launcher button opens.",
            label = "Launcher app", default = "", picker = "package", scope = Scope.DEVICE,
            maxChars = 255,
            help = "App the Launcher button brings forward. Blank auto-picks an app. Selecting Panel launcher (Panel Assistant) also makes and keeps Panel Assistant the Android Home app.",
        ),
        SettingSpec(
            key = "tame_vendor_packages", type = SettingType.STRING, group = "System",
            tier = Tier.ADVANCED,
            label = "Vendor package selections", default = "", scope = Scope.DEVICE, hidden = true,
            maxChars = TamePackagePolicy.MAX_BYTES,
            help = "Backup-only storage for package selections managed by the Vendor packages card.",
            validate = TamePackagePolicy::normalize,
        ),
        // Read by the HTTP listener on every request (RestApiGate), so it needs no live handler. Only the owner
        // sets it: Panel Assistant, profiles and a LAN HTTP client cannot, and an import or restore ignores it.
        SettingSpec(
            key = "rest_api", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "The panel's HTTP API for your own scripts. Panel Assistant does not need it.",
            label = "REST API", default = "false", scope = Scope.DEVICE,
            help = "**What it is:** the panel's HTTP API, which your own scripts and tools can call on port 8888. Panel Assistant does not need it: it manages the panel over its own connection to Home Assistant.\n\n" +
                "**When it is off:** it stays available while Panel Assistant sets the panel up, and switches off once Panel Assistant 1.1 or later manages the panel. If you signed in with your own Home Assistant account and Panel Assistant verified the connection, removing the panel from Panel Assistant can turn the API back on until you set the panel up again. This setting still shows Off. With managed setup, the API stays off after removal.\n\n" +
                "**Turning it on:** anyone on your network can then call it, with no password.",
        ),
        SettingSpec(
            key = "usb_adb_persist", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Restore USB debugging after restart or vendor resets on Meta Portal.",
            label = "Keep USB ADB on", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "**Optional:** off by default. On Meta Portal devices, vendor services can turn USB debugging off at startup or during background sync.\n\n**What it does:** while enabled, Panel Assistant restores Android's USB debugging setting (`adb_enabled`) at startup and when it is turned off, using the `WRITE_SECURE_SETTINGS` permission granted at install.\n\n**USB only:** network (TCP) ADB cannot be persisted across restarts by an ordinary app; only USB debugging is restored.\n\n**Turning it off:** stops restoring USB debugging and leaves its current Android state as it is.",
            availableWhen = { it.canPersistUsbAdb },
        ),
        SettingSpec(
            key = "network_adb", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Security risk. Leaves ADB open on port 5555, across restarts.",
            label = "Network ADB", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "**What it does:** leaves classic ADB listening on TCP port 5555, across restarts and reconnects, for your own tools.\n\n**Security risk:** anyone on your network may be able to control the panel fully, often with no password. Turn it on only while you need it, on a network you trust.\n\n**Turning it off:** closes the ADB that Panel Assistant opened. ADB that something else opened, such as the panel's own system, stays open; Keep ADB off closes that too.\n\n**With Keep ADB off:** turning this on also turns off the Keep ADB off option.",
            availableWhen = { it.networkAdb },
            ha = haEntity("switch", "network_adb") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "adb_keep_off", type = SettingType.BOOL, group = "System",
            tier = Tier.ADVANCED, summary = "Optional lock-down. Closes ADB once the panel connects to Home Assistant.",
            label = "Keep ADB off", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "**Optional:** Panel Assistant works over its own connection to Home Assistant and does not need ADB on this panel. Leave this off if you use ADB yourself, for example with Network ADB.\n\n" +
                "**What it does:** Panel Assistant closes ADB, over the network and over USB, whatever opened it, and keeps it closed. It can do so only while the panel is connected to Home Assistant, so ADB can stay open for a while, for example after a restart; Network ADB says when it is open.\n\n" +
                "**Why turn it on:** ADB can let anyone on your network control the panel fully, often with no password.\n\n" +
                "**With Network ADB:** turning on Network ADB turns this off; turning this on turns Network ADB off.\n\n" +
                "**Turning it off:** if Keep ADB off was holding ADB closed, ADB opens again and Network ADB reads on; turn Network ADB off to close it.",
            availableWhen = { it.networkAdb },
        ),
        // ---- Voice -------------------------------------------------------------------------------
        // The panel as a Home Assistant voice satellite through Panel Assistant: which wake words it
        // listens for, which Assist pipeline each one runs, and how its microphone is used. Every spec
        // is offered wherever the panel has a microphone, proven by its profile or reported by Android
        // and checked by the panel's own capture; only an absent one hides them.
        SettingSpec(
            key = "voice_enabled", type = SettingType.BOOL, group = "Voice",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Listen for a wake word and send speech to Assist.",
            label = "Voice assistant", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            availableWhen = { it.microphone.offered },
        ),
        // The owner's own microphone mute, whether or not the voice assistant is on: it closes the panel's
        // capture for the wake word, Assist, the camera's room audio and dashboard pages alike. A switch in
        // Home Assistant, on by default there, so an automation can mute a panel as readily as the owner.
        SettingSpec(
            key = "microphone_mute", type = SettingType.BOOL, group = "Voice",
            tier = Tier.BASIC, summary = "Stop all listening: the voice assistant, the camera's room audio and dashboard pages.",
            label = "Microphone mute", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "While on, the wake word and Assist stop listening and camera streams carry no sound. A call on a dashboard, such as an intercom card, stays connected but sends only silence, so Android may still show the microphone in use; you can unmute at any time. Android's own microphone mute, where a panel has one, is separate.",
            availableWhen = { it.microphone.offered },
            haExposedByDefault = true,
            ha = haEntity("switch", "microphone_mute") {
            },
        ),
        SettingSpec(
            key = "voice_wake_words", type = SettingType.STRING, group = "Voice", picker = "voice_wake_words",
            tier = Tier.BASIC, summary = "Wake words to listen for.",
            label = "Wake words", default = "[\"okay_nabu\"]", scope = Scope.DEVICE,
            maxChars = 512,
            help = "The wake words to listen for: the bundled Okay Nabu, Hey Jarvis, Hey Mycroft and Alexa, " +
                "and any you import below.",
            availableWhen = { it.microphone.offered },
            validate = ::validateVoiceWakeWords,
        ),
        SettingSpec(
            key = "voice_pipelines", type = SettingType.STRING, group = "Voice", picker = "voice_pipelines",
            tier = Tier.ADVANCED, summary = "Which Assist pipeline each wake word runs.",
            label = "Wake word pipelines", default = "{}", scope = Scope.DEVICE,
            maxChars = 2_048,
            help = "Which Home Assistant Assist pipeline each wake word runs. A wake word left on the preferred " +
                "pipeline follows whichever pipeline Home Assistant prefers.",
            availableWhen = { it.microphone.offered },
            validate = ::validateVoicePipelines,
        ),
        SettingSpec(
            key = "voice_audio_source", type = SettingType.ENUM, group = "Voice",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "Android audio source for the listener.",
            label = "Audio source", default = "voice_recognition",
            options = listOf("voice_recognition", "mic", "voice_communication"),
            scope = Scope.DEVICE,
            availableWhen = { it.microphone.offered },
        ),
        // The capture route: Automatic follows the panel's profile, and the built-in 16 kHz mono route
        // where it declares none. Each value can be tried on a panel through the config API without a new
        // build; whatever is chosen, the listener still receives 16 kHz mono.
        SettingSpec(
            key = "voice_capture_rate", type = SettingType.ENUM, group = "Voice",
            tier = Tier.ADVANCED, summary = "Sample rate the microphone is opened at.",
            label = "Capture rate", default = "auto",
            options = listOf("auto", "16000", "44100", "48000"),
            scope = Scope.DEVICE,
            help = "The rate the panel asks Android to record at. Audio is converted to 16 kHz before the wake word and Assist hear it.\n\n**Automatic** uses the rate the panel's profile declares, or 16 kHz. If Android refuses a rate, the panel falls back to 16 kHz mono rather than going deaf.",
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_capture_channels", type = SettingType.ENUM, group = "Voice",
            tier = Tier.ADVANCED, summary = "Record one channel or two.",
            label = "Capture channels", default = "auto",
            options = listOf("auto", "1", "2"),
            scope = Scope.DEVICE,
            help = "How many channels the panel asks Android to record. Two channels are mixed down to one as the downmix setting says.\n\n**Automatic** uses the profile's channel count, or one.",
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_capture_downmix", type = SettingType.ENUM, group = "Voice",
            tier = Tier.ADVANCED, summary = "How two recorded channels become one.",
            label = "Channel mix", default = "auto",
            options = listOf("auto", "dominance", "average", "left", "right"),
            scope = Scope.DEVICE,
            help = "Applies only when two channels are recorded.\n\n- **Dominance** takes a channel on its own when it is at least four times louder than the other, and averages them otherwise, so a dead channel does not halve the signal.\n- **Average** always mixes the two equally.\n- **Left** or **Right** keeps one channel.\n\n**Automatic** uses the profile's choice, or dominance.",
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_sensitivity", type = SettingType.ENUM, group = "Voice",
            tier = Tier.ADVANCED, summary = "How readily the wake word triggers.",
            label = "Wake sensitivity", default = "normal",
            options = listOf("low", "normal", "high"),
            scope = Scope.DEVICE,
            help = "Wake-word detector threshold, applied as an offset to the model's cutoff score.\n\n- **Low** requires a clearer match: fewer false wakes, more likely to miss a quiet or distant call.\n- **Normal** applies no offset.\n- **High** matches more readily: faster to wake, more false triggers.",
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_require_speech", type = SettingType.STRING, group = "Voice", picker = "voice_require_speech",
            tier = Tier.ADVANCED, summary = "Ignore a wake word heard while nobody speaks.",
            label = "Require speech to wake", default = "[]", scope = Scope.DEVICE,
            maxChars = 512,
            help = "A ticked wake word wakes the panel only if the panel also hears someone speaking at that moment.\n\n" +
                "**Tick one** if the panel wakes by itself in a quiet room. This does not stop wakes set off by a " +
                "television or a conversation, and the panel may occasionally ignore you.\n\n" +
                "Only the wake words this check works well with are listed.",
            availableWhen = { it.microphone.offered },
            validate = ::validateVoiceRequireSpeech,
        ),
        SettingSpec(
            key = "voice_mic_gain_db", type = SettingType.INT, group = "Voice",
            tier = Tier.ADVANCED, summary = "Amplify speech sent to Home Assistant for transcription.",
            label = "Microphone gain (dB)", default = "0",
            min = MicrophoneGain.MIN_DB.toDouble(), max = MicrophoneGain.MAX_DB.toDouble(), step = 1.0,
            scope = Scope.DEVICE,
            help = "Amplifies the audio sent to Home Assistant for transcription.\n\nThese panels expose no platform noise suppression or automatic gain control, so a panel heard from across the room may wake reliably and still transcribe poorly: wake-word detection adapts to a quiet signal on its own and speech-to-text does not.\n\n**Raise this** if commands are missed or mistranscribed while the wake word works. Wake-word detection is deliberately left on the unamplified signal.",
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_wake_chime", type = SettingType.BOOL, group = "Voice",
            tier = Tier.BASIC, summary = "Turn off to speak immediately after the wake word. Visual feedback stays on.",
            label = "Wake sound", default = "true", scope = Scope.DEVICE,
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_stop_word", type = SettingType.BOOL, group = "Voice",
            tier = Tier.ADVANCED, summary = "Say \"stop\" to end a reply, an announcement or a ringing timer.",
            label = "Stop word", default = "true", scope = Scope.DEVICE,
            availableWhen = { it.microphone.offered },
        ),
        SettingSpec(
            key = "voice_thinking_sound", type = SettingType.BOOL, group = "Voice",
            tier = Tier.BASIC, summary = "Play a soft sound while Assist works out its answer.",
            label = "Thinking sound", default = "true", scope = Scope.DEVICE,
            availableWhen = { it.microphone.offered },
        ),
        // Room noise (maintainer, 2026-12-04): its own opt-in, off by default and independent of voice. Only the
        // level leaves the panel; no audio is stored or sent.
        SettingSpec(
            key = "room_noise_sensor", type = SettingType.BOOL, group = "Voice",
            tier = Tier.BASIC, summary = "Report how loud the room is to Home Assistant.",
            label = "Room noise sensor", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "Measures how loud the room is, in decibels above this panel's own quiet level, and reports the number to Home Assistant.\n\nOnly the number leaves the panel: no sound is recorded or sent. When voice is off, turning this on opens the microphone for the measurement alone. The panel's own replies and announcements are left out of the reading.",
            availableWhen = { it.microphone.offered },
            ha = haEntity("switch", "room_noise_sensor") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "adaptive_volume", type = SettingType.BOOL, group = "Voice",
            tier = Tier.BASIC, summary = "Speak replies and announcements more softly in a quiet room.",
            label = "Adaptive voice volume", default = "false", scope = Scope.DEVICE,
            liveApply = true,
            help = "Uses the room noise sensor to set the volume of the assistant's replies and announcements: softer in a quiet room, up to the panel volume in a noisy one. Music and other media stay at the panel volume.\n\nChanging the panel volume by hand holds it until the room gets noticeably louder or quieter. Needs the room noise sensor on.",
            availableWhen = { it.microphone.offered },
            ha = haEntity("switch", "adaptive_volume") {
                entityCategory("config")
            },
        ),
        SettingSpec(
            key = "adaptive_volume_quiet_percent", type = SettingType.INT, group = "Voice",
            tier = Tier.ADVANCED, summary = "Reply volume in a quiet room, as a share of the panel volume.",
            label = "Adaptive volume in a quiet room (%)", default = "70", min = 0.0, max = 100.0, step = 5.0,
            scope = Scope.DEVICE,
            liveApply = true,
            help = "How loud replies and announcements are in a quiet room, as a percentage of the panel volume. They rise to the full panel volume as the room gets louder.",
            availableWhen = { it.microphone.offered },
        ).let { spec ->
            spec.copy(ha = haEntity("number", "adaptive_volume_quiet") {
                range(spec.intRange.first, spec.intRange.last, 5)
                unit("%")
                entityCategory("config")
            })
        },
        // Wake clips (protocol section 29): an end time, never a switch, so collection always stops by itself.
        SettingSpec(
            key = "voice_wake_clips_until", type = SettingType.LONG, group = "Voice", picker = "voice_wake_clips",
            tier = Tier.ADVANCED, summary = "Let Home Assistant keep the sound that set off the wake word, so you can hear it.",
            label = "Keep wake clips", default = "0", scope = Scope.DEVICE,
            help = "Saves up to 3 seconds of the sound before each wake that starts a conversation and sends it to Home " +
                "Assistant, so you can hear what set it off. Home Assistant deletes each clip about 30 days after " +
                "receiving it.\n\nCollection stops by itself after at most 7 days. While Home Assistant cannot take " +
                "clips, the panel holds at most ${io.panelassistant.android.assist.WakeClips.MAX_CLIPS}, then saves " +
                "no more until some are collected.",
            availableWhen = { it.microphone.offered && it.wakeClips },
            validate = ::validateWakeClipsUntil,
        ),
        // ---- Sensors -----------------------------------------------------------------------------
        // Live panel readings. These rows carry no editable value; the Configure pip controls whether
        // each reading's existing entity is reported to Home Assistant. Screen and volume deliberately
        // keep their historical commandable entity types/identities rather than creating duplicate
        // numeric sensors: HA natively presents light brightness as a percentage and volume is 0..100%.
        SettingSpec(
            key = "screen", type = SettingType.INT, group = "Sensors",
            tier = Tier.BASIC, summary = "Screen state and brightness.",
            label = "Screen brightness", default = "",
            help = "Current screen state and brightness. Home Assistant presents the light's native 0–255 brightness as a percentage.",
            haExposedByDefault = true,
            ha = haEntity("light", "screen", readOnly = true) {
            },
        ),
        SettingSpec(
            key = "volume", type = SettingType.INT, group = "Sensors",
            tier = Tier.ADVANCED, summary = "Panel media volume.",
            label = "Panel volume", default = "",
            help = "Current panel media volume reported on its native 0–100 percent scale.",
            haExposedByDefault = true,
            // With a speaker, the volume is the media player's and always reported (PanelStateCore).
            availableWhen = { !it.hasSpeaker },
            ha = haEntity("number", "volume", readOnly = true) {
                range(0, 100, 1)
                unit("%")
            },
        ),
        SettingSpec(
            key = "illuminance", type = SettingType.INT, group = "Sensors",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Ambient light from the panel sensor.",
            label = "Ambient light", default = "",
            haExposedByDefault = true,
            availableWhen = { it.hasLight },
            ha = haEntity("sensor", "illuminance", readOnly = true, periodicRefresh = true) {
                deviceClass("illuminance")
                unit("lx")
                stateClass("measurement")
            },
        ),
        SettingSpec(
            key = "room_noise_level", type = SettingType.INT, group = "Sensors",
            tier = Tier.BASIC, summary = "How loud the room is, above this panel's quiet level.",
            label = "Room noise level", default = "",
            help = "Decibels above this panel's own quiet level. Reported only while the Room noise sensor setting is on.",
            haExposedByDefault = true,
            availableWhen = { it.microphone.offered },
            ha = haEntity("sensor", "room_noise_level", readOnly = true) {
                unit("dB")
                stateClass("measurement")
            },
        ),
        SettingSpec(
            key = "proximity", type = SettingType.BOOL, group = "Sensors",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Learned near or far occupancy.",
            label = "Proximity", default = "",
            haExposedByDefault = true,
            availableWhen = { it.hasLearnedProximity },
            ha = haEntity("binary_sensor", "proximity", readOnly = true) {
                deviceClass("occupancy")
            },
        ),
        SettingSpec(
            key = "proximity_level", type = SettingType.INT, group = "Sensors",
            tier = Tier.BASIC, summary = "Learned proximity level, 0 to 100 percent.",
            label = "Proximity level", default = "",
            help = "Normalised learned proximity level from 0 to 100 percent; binary sources report 0 or 100.",
            haExposedByDefault = true,
            availableWhen = { it.hasLearnedProximity },
            ha = haEntity("sensor", "proximity_level", readOnly = true, periodicRefresh = true) {
                unit("%")
                stateClass("measurement")
            },
        ),
        SettingSpec(
            key = "auto_sleep_activity", type = SettingType.BOOL, group = "Sensors",
            tier = Tier.ADVANCED, summary = "Whether auto-sleep is holding the panel awake.",
            label = "Auto-sleep activity", default = "",
            help = "Whether the auto-sleep policy is currently holding the panel awake. The Home Assistant entity provides the activity history timeline.",
            haExposedByDefault = false,
            ha = haEntity("binary_sensor", "auto_sleep_activity", readOnly = true) {
            },
        ),
        SettingSpec(
            key = "temperature", type = SettingType.FLOAT, group = "Sensors",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Temperature from Android's panel sensor.",
            label = "Temperature", default = "",
            haExposedByDefault = true,
            availableWhen = { it.hasTemperature },
            ha = haEntity("sensor", "temperature", readOnly = true, periodicRefresh = true) {
                deviceClass("temperature")
                unit("°C")
                stateClass("measurement")
            },
        ),
        SettingSpec(
            key = "humidity", type = SettingType.FLOAT, group = "Sensors",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "Humidity from Android's panel sensor.",
            label = "Humidity", default = "",
            haExposedByDefault = true,
            availableWhen = { it.hasHumidity },
            ha = haEntity("sensor", "humidity", readOnly = true, periodicRefresh = true) {
                deviceClass("humidity")
                unit("%")
                stateClass("measurement")
            },
        ),

        // ---- Diagnostics -------------------------------------------------------------------------
        // Publish-only panel telemetry (readOnly sensors), all OPT-IN (haExposedByDefault=false): the
        // panel stays quiet in HA until a pip is enabled. Values come from [metrics.PanelMetrics] and
        // are reported once on every local pass, changed or not. (Issue #19)
        SettingSpec(
            key = "diag_ip", type = SettingType.STRING, group = "Diagnostics",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.BASIC, summary = "This panel's local IPv4 address.",
            label = "IP address", default = "",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_ip", readOnly = true) {
                textValue()
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_cpu", type = SettingType.INT, group = "Diagnostics",
            tier = Tier.BASIC, summary = "Overall CPU busy percentage.",
            label = "CPU usage", default = "",
            help = "How busy the panel's processor is overall, as a percentage. " +
                "If this panel cannot provide it, there is no reading.",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_cpu", readOnly = true, periodicRefresh = true) {
                unit("%")
                stateClass("measurement")
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_memory", type = SettingType.INT, group = "Diagnostics",
            tier = Tier.BASIC, summary = "Used memory as a percentage.",
            label = "Memory usage", default = "",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_memory", readOnly = true, periodicRefresh = true) {
                unit("%")
                stateClass("measurement")
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_soc_temp", type = SettingType.FLOAT, group = "Diagnostics",
            tier = Tier.BASIC, summary = "Processor temperature.",
            label = "SoC temperature", default = "",
            help = "Processor temperature. If this panel cannot provide it, there is no reading.",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_soc_temp", readOnly = true, periodicRefresh = true) {
                deviceClass("temperature")
                unit("°C")
                stateClass("measurement")
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_boot", type = SettingType.STRING, group = "Diagnostics",
            tier = Tier.ADVANCED, summary = "When the panel last started.",
            label = "Last boot time", default = "",
            help = "When the panel last booted (a timestamp — HA shows the elapsed uptime).",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_boot", readOnly = true) {
                deviceClass("timestamp")
                textValue()
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_app_start", type = SettingType.STRING, group = "Diagnostics",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "When the panel app started, even if the panel stayed on.",
            label = "App start time", default = "",
            haExposedByDefault = false,
            ha = haEntity("sensor", "diag_app_start", readOnly = true) {
                deviceClass("timestamp")
                textValue()
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_app_exit", type = SettingType.STRING, group = "Diagnostics",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "Why the panel app last stopped, if Android recorded a reason.",
            label = "Last app exit reason", default = "",
            haExposedByDefault = false,
            availableWhen = { it.hasAppExitInfo },
            ha = haEntity("sensor", "diag_app_exit", readOnly = true) {
                textValue()
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_wifi_ssid", type = SettingType.STRING, group = "Diagnostics",
            tier = Tier.ADVANCED, summary = "Current Wi-Fi network name.",
            label = "Wi-Fi network", default = "",
            help = "Current Wi-Fi network name while Wi-Fi is the active connection. This can identify a location and enters HA history when exposed; Android may hide it unless network-information permission is available.",
            haExposedByDefault = false,
            availableWhen = { it.hasWifiSsid },
            ha = haEntity("sensor", "diag_wifi_ssid", readOnly = true) {
                textValue()
                entityCategory("diagnostic")
            },
        ),
        SettingSpec(
            key = "diag_wifi_rssi", type = SettingType.INT, group = "Diagnostics",
            tier = Tier.ADVANCED, summary = "Current Wi-Fi signal strength.",
            label = "Wi-Fi signal strength", default = "",
            help = "Current Wi-Fi received signal strength in dBm while Wi-Fi is the active connection.",
            haExposedByDefault = false,
            availableWhen = { it.hasWifi },
            ha = haEntity(
                "sensor",
                "diag_wifi_rssi",
                readOnly = true, periodicRefresh = true,
            ) {
                deviceClass("signal_strength")
                unit("dBm")
                stateClass("measurement")
                entityCategory("diagnostic")
            },
        ),
        // Rolling Wi-Fi outage counts — actual loss of the panel's Wi-Fi default network, observed
        // through ConnectivityManager. Never derived from the Home Assistant socket, whose restarts
        // are not the network's fault. See control/WifiOutageTracker.kt.
        SettingSpec(
            key = "diag_wifi_outages_24h", type = SettingType.INT, group = "Diagnostics",
            tier = Tier.ADVANCED, summary = "Short Wi-Fi dropouts in the last 24 hours.",
            label = "Wi-Fi outages (24 h)", default = "",
            help = "Short Wi-Fi dropouts in the rolling last 24 hours. Counts loss of the panel's active Wi-Fi connection only — Home Assistant outages are never counted. If the panel had to cap what it stores, the sensor's is_lower_bound attribute says the value is a floor.",
            haExposedByDefault = false,
            availableWhen = { it.hasWifi },
            ha = haEntity(
                "sensor",
                "diag_wifi_outages_24h",
                readOnly = true, periodicRefresh = true,
            ) {
                stateClass("measurement")
                entityCategory("diagnostic")
            },
        ),

        // ---- Room climate (exact authenticated input layouts only) ----------------------------------
        // Real environmental sensors (NOT entity_category=diagnostic), reported by default like the
        // other readings in the Sensors card.
        // Read through the helper; only offered where the layout is proven.
        SettingSpec(
            key = "room_temp", type = SettingType.FLOAT, group = "Sensors",
            tier = Tier.ADVANCED, summary = "Room temperature from the climate sensor.",
            label = "Room temperature", default = "",
            help = "Room air temperature from the panel's supported climate sensor (calibration offset applied).",
            haExposedByDefault = true, availableWhen = { it.hasCht8305 },
            ha = haEntity("sensor", "room_temp", readOnly = true, periodicRefresh = true) {
                deviceClass("temperature")
                unit("°C")
                stateClass("measurement")
            },
        ),
        SettingSpec(
            key = "room_humidity", type = SettingType.INT, group = "Sensors",
            shortDescriptionUsefulInPopover = true,
            tier = Tier.ADVANCED, summary = "Room humidity from the climate sensor.",
            label = "Room humidity", default = "",
            haExposedByDefault = true, availableWhen = { it.hasCht8305 },
            ha = haEntity("sensor", "room_humidity", readOnly = true, periodicRefresh = true) {
                deviceClass("humidity")
                unit("%")
                stateClass("measurement")
            },
        ),
        // Self-heat calibration trim (°C) added to the reported room temperature. Advanced + local-only
        // (no HA entity); the profile carries a baseline and this is an additional user trim. API-settable.
        SettingSpec(
            key = "room_temp_offset", type = SettingType.FLOAT, group = "Sensors",
            tier = Tier.ADVANCED, summary = "Correction added to the room temperature, in °C.",
            label = "Room temperature offset", default = "0", scope = Scope.DEVICE,
            min = -20.0, max = 20.0, step = 0.1, availableWhen = { it.hasCht8305 },
            help = "Correction (°C) added to the reported room temperature — usually negative, since panel " +
                "self-heating reads high. Per-panel (depends on mounting), so not cloned by a fleet push.",
        ),
    )

    private val byKey: Map<String, SettingSpec> = SPECS.associateBy { it.key }

    fun spec(key: String): SettingSpec? = byKey[key]

    /** Registry values accepted by validated configuration flows; excludes publish-only sensors. */
    fun settable(): List<SettingSpec> = SPECS.filterNot { it.readOnly }

    /** Derived subsystem state which no user route accepts as a desired value. It remains settable only
     * so a validated private backup can restore the owning entity-learning state atomically. */
    val machineOwnedKeys: Set<String> = setOf("dashboard_entity_learning_applied")

    /**
     * Settings only the owner may change: from the settings page on the panel, over its `/ui` socket or through the
     * sidebar. A LAN HTTP client, Panel Assistant and a profile cannot set them, and an import, restore or rollback
     * leaves them as they are.
     */
    val ownerOnlyKeys: Set<String> = setOf("rest_api", "voice_wake_clips_until")

    /**
     * Home Assistant server binding, sign-in credentials and TLS trust. These belong to a panel's own
     * Home Assistant connection, never to a shareable hardware profile's `setting_defaults`.
     */
    val haSignInKeys: Set<String> = setOf(
        "ha_url",
        "ha_token",
        "ha_refresh_token",
        "ha_token_expiry",
        "ha_client_id",
        io.panelassistant.android.security.HaServerTrust.SETTING_KEY,
    )

    /** True when [spec] carries a credential or Home Assistant sign-in setting that a profile may never supply. */
    fun isProfileForbiddenCredential(spec: SettingSpec): Boolean =
        spec.secret || spec.type == SettingType.PASSWORD || spec.key in haSignInKeys

    /** User-controlled registry values whose public writer is the specialized Entities API rather than
     * the generic `/config` form. The behavioural contract exercises those owners separately. */
    val specializedUserOwnedKeys: Set<String> = setOf(
        "dashboard_entity_overrides",
        "dashboard_entity_auto_static",
        "dashboard_entity_auto_runtime",
    )

    /** Exact reasoned set which the direct form must reject instead of reading and dropping. */
    val directPostExcludedKeys: Set<String> = machineOwnedKeys + specializedUserOwnedKeys

    /** User-submittable SettingsRegistry entries on the direct HTTP configuration route. */
    fun directPostable(): List<SettingSpec> = settable().filterNot { it.key in directPostExcludedKeys }

    /** Every spec with a persisted expose-to-HA decision, including publish-only telemetry. */
    fun haCapable(): List<SettingSpec> = SPECS.filter { it.ha != null }

    /** Settable settings whose durable desired state must be applied through the shared live path. */
    fun liveApplyKeys(): List<String> = SPECS.filter { it.liveApply }.map { it.key }

    /** When the built-in renderer shows a change to [key] on Android [sdkInt]: never
     *  [RendererApply.RELOAD_BEFORE_ANDROID_10], and [RendererApply.NONE] for a key it never reads. */
    fun rendererApply(key: String, sdkInt: Int): RendererApply = when (val apply = byKey[key]?.renderer) {
        null -> RendererApply.NONE
        RendererApply.RELOAD_BEFORE_ANDROID_10 -> if (sdkInt < 29) RendererApply.RELOAD else RendererApply.LIVE
        else -> apply
    }

    /** The settings whose change the dashboard on screen shows only after a load, rebuild or re-admission. */
    fun rendererDeferredKeys(sdkInt: Int): List<String> = SPECS.map { it.key }.filter {
        rendererApply(it, sdkInt) in setOf(RendererApply.RELOAD, RendererApply.REBUILD, RendererApply.READMIT)
    }

    /** Config-key prefix for the per-setting "expose to HA" pip toggles. These booleans persist in
     *  SharedPreferences and travel in config bundles, so the string is a stored-format contract —
     *  the sole owner of the parse/construct convention lives here rather than at each call site. */
    const val HA_EXPOSE_PREFIX = "ha_expose_"
    fun persistedExposureDefaults(): Map<String, Boolean> =
        haCapable().associate { exposureKey(it) to it.haExposedByDefault }

    fun isPersistedExposure(key: String): Boolean =
        parseExposure(key) != null

    /** Config entities that were implicitly exposed before schema 4; used only to preserve upgrades. */
    val LEGACY_DEFAULT_ON_HA_EXPOSURES: Set<String> = setOf(
        "wake_on_wave", "auto_sleep", "navbar_mode",
        "auto_brightness", "touch_sound", "cpu_governor",
    )

    /** The persisted config key for a spec's expose-to-HA pip — byte-identical to `"ha_expose_$key"`. */
    fun exposureKey(spec: SettingSpec): String = "$HA_EXPOSE_PREFIX${spec.key}"

    /** Resolve an `ha_expose_<key>` parameter name to the HA-capable spec it toggles, or null when the
     *  name is not an exposure key, names no registered setting, or names a setting that is never an HA
     *  entity (`ha == null`). The `ha != null` filter is what gates which specs get an expose pip. */
    fun parseExposure(name: String): SettingSpec? =
        name.takeIf { it.startsWith(HA_EXPOSE_PREFIX) }
            ?.removePrefix(HA_EXPOSE_PREFIX)
            ?.let(::spec)
            ?.takeIf { it.ha != null }
}

/** Any proximity sensor starts in Automatic; with none, presence comes from Home Assistant. */
internal fun presenceModeDefault(caps: Capabilities): String = if (caps.hasProximity) "automatic" else "home_assistant"

/** Fresh defaults use the same resolved navigation presence as Native-mode admission. A catalog-backed
 * panel with neither Recents nor buttons gets the swipe-revealed bar whatever its firmware claims; unknown
 * hardware must not be mistaken for measured absence. Stored choices are handled by Config. */

internal fun navbarModeDefault(caps: Capabilities): String {
    if (caps.hasNativeNavbar) return "Native"
    if (caps.hardwareDeclarationsKnown && !caps.hasRecents && !caps.hasEvdevButtons) return "Swipe reveal"
    return if (caps.androidShowsNavbar == false) "Swipe reveal" else "Off"
}

internal fun normalizeHttpOriginUrl(raw: String): String? {
    val uri = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return null
    if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null
    ) return null
    return uri.toString().trimEnd('/')
}
