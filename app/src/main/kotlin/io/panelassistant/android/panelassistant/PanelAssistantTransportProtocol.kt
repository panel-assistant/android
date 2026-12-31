package io.panelassistant.android.panelassistant

import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.restartPhases
import io.panelassistant.android.sensors.startingIntegrationNames
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** What this panel says about itself in `panel_assistant/hello`. */
internal data class PanelAssistantHelloIdentity(
    /** Lowercase hex discovery identity; null until an installation identity is durable. */
    val did: String?,
    val appVersion: String,
    val appVersionCode: Int,
    val httpPort: Int = io.panelassistant.android.Config.DEFAULT_PORT,
)

/** Session-only authority for admitting panel-app candidates. Never persisted while PA is offline. */
internal data class PanelAssistantUpdatePolicy(val protocolMin: Int, val protocolMax: Int, val prerelease: Boolean)

/** The integration's accepted reply: what this session may use and whom it talks to. */
internal data class PanelAssistantSession(
    val protocol: Int,
    val token: String,
    val capabilities: List<String>,
    val integrationVersion: String,
    val connection: io.panelassistant.android.HaConnectionAdvertisement? = null,
    val lifecycle: HaLifecycleNotice? = null,
    val updatePolicy: PanelAssistantUpdatePolicy? = null,
    /** Panel Assistant's voice stream pairing, present exactly when the session granted `voice_stream_session`. */
    val voiceStream: PanelAssistantVoiceStreamGrant? = null,
    /**
     * The Panel Assistant config entry this panel belongs to, which names its device
     * `(panel_assistant, <entry_id>)`. Optional: an integration older than 0.9.0 omits it, and a malformed
     * value is treated as absent, so the panel falls back to proving the entry through the entity registry.
     */
    val entryId: String? = null,
    /** Approximate visible-state total; older integrations omit this advisory field. */
    val expectedEntityCount: Int? = null,
    /** Session-only source minimum priorities; absent unless `logs` was granted. */
    val logs: Map<String, Int>? = null,
    val logsStream: String? = null,
    /**
     * The Home Assistant facts Panel Assistant states for this panel (`ha`: device id, Area, site, pipelines),
     * unvalidated; [PanelAssistantHaFactsStore] keeps only well-formed sections. Optional: older integrations omit it.
     */
    val haFacts: JSONObject? = null,
    /** Panel Assistant accepted the hello's `bluetooth` offer at version 1, so `report_ble` may be sent. */
    val bluetooth: Boolean = false,
    /** The hello result's `presence` (protocol section 28.1), unvalidated; null when absent or not an object. */
    val presence: JSONObject? = null,
    /** The hello result carried a `presence` field; a Panel Assistant that serves none (1.0.x) omits it. */
    val presenceReplied: Boolean = false,
    /** The `presence` offer the hello carried, set by the transport owner; null when it made none. */
    val presenceOffer: JSONObject? = null,
    /** The hello result's `lights`, unvalidated; null when absent or not an object. */
    val lights: JSONObject? = null,
    /** The hello result carried a `lights` field; a Panel Assistant that serves no lights omits it. */
    val lightsReplied: Boolean = false,
    /** The `lights` offer the hello carried, set by the transport owner; null when it made none. */
    val lightsOffer: JSONObject? = null,
    /** True when this session's voice runs can name a pipeline. */
    val voiceRunPipeline: Boolean = false,
    /** True when Panel Assistant takes a broadcast spoken at this panel (`broadcast_audio`); an older one must not be sent it. */
    val broadcastAudio: Boolean = false,
    /** True when Panel Assistant moves this panel's device between Areas for it (`area_command`); an older one cannot. */
    val areaCommand: Boolean = false,
    /** The address the session's socket connected to (not part of the reply); null when the connector cannot tell. */
    val connectedPeer: java.net.InetAddress? = null,
    /** The paired Panel Assistant's ECDSA public verification key, in lowercase hex SPKI form. */
    val restApiFallbackKey: String? = null,
    /** Audio was offered alongside the granted notification capabilities for this hello. */
    val notificationAudio: Boolean = false,
    /** Panel Assistant granted `managed_profiles` at version 1, so it manages this panel's profiles centrally. */
    val managedProfiles: Boolean = false,
    /** The `bluetooth` grant also carried `gatt`, so Panel Assistant may ask this panel to connect to devices. */
    val bluetoothConnections: Boolean = false,
    /** Panel Assistant granted `support_report`, so it uploads this panel's support reports. */
    val supportReport: Boolean = false,
    /** Panel Assistant answered the hello's `wake_clips` offer (section 29), so `report_wake_clip` may be sent. */
    val wakeClips: Boolean = false,
    /** This paired integration can deliver a replacement Home Assistant certificate over managed ADB. */
    val haCertificateRecovery: Boolean = false,
) {
    /** The session token is a bearer for this session's requests; keep it out of logs. */
    override fun toString(): String =
        "PanelAssistantSession(protocol=$protocol, capabilities=$capabilities, integrationVersion=$integrationVersion)"
}

/**
 * Panel Assistant's voice stream for this panel (`hello` result field `voice_stream_session`): the Sendspin
 * server's public key the panel must find over the session, and the long-term pairing key the two share.
 * The key is a secret: never logged.
 */
internal class PanelAssistantVoiceStreamGrant(
    val serverId: String,
    psk: ByteArray,
    val speakerReady: Boolean = false,
    /** Panel Assistant takes `voice_stream_result`; an older one must not be sent it. */
    val playbackReceipt: Boolean = false,
) {
    private val psk = psk.copyOf()

    fun psk(): ByteArray = psk.copyOf()

    override fun toString(): String = "PanelAssistantVoiceStreamGrant(serverId=$serverId)"
}

internal sealed interface PanelAssistantHelloOutcome {
    data class Accepted(val session: PanelAssistantSession) : PanelAssistantHelloOutcome

    /** An error result; [code] is Core's or the integration's closed code, never display text. */
    data class Refused(val code: String) : PanelAssistantHelloOutcome
}

/**
 * The browser a sidebar relay request came from (protocol section 20.2): the Home Assistant [user] Panel Assistant
 * checked, and the relay [connection] that carries that browser's requests. Either is null when the event's
 * `origin` was present but malformed, which no relayed request may run with.
 */
internal data class PanelAssistantRelayOrigin(val user: String?, val connection: String?) {
    val valid: Boolean get() = user != null && connection != null
}

/** An event delivered on the `hello` subscription. */
internal sealed interface PanelAssistantSessionEvent {
    data class Closed(val reason: String) : PanelAssistantSessionEvent

    data class Lifecycle(val notice: HaLifecycleNotice) : PanelAssistantSessionEvent

    /**
     * A command for [channel]. [session] is the token the integration sent it for, compared with the live
     * session before anything runs; [value] is the typed wire value, JSON null for a button press.
     * [deadlineMs] is null when the event carried a malformed or out-of-range deadline.
     */
    data class Command(
        val commandId: String,
        val session: String?,
        val channel: String?,
        val value: Any?,
        val deadlineMs: Long?,
        /** Present when Panel Assistant relays this command from the sidebar; absent for its own. */
        val origin: PanelAssistantRelayOrigin? = null,
    ) : PanelAssistantSessionEvent

    /**
     * A management request on a session that granted `management`: [op] `snapshot`, `settings`, or a name
     * per REST path (protocol section 20.3). Its [session], [commandId] and [deadlineMs] mean what a
     * command's do; [settings] is null when absent or malformed; [args] is the request's arguments, null
     * when absent or not an object.
     */
    data class Manage(
        val commandId: String,
        val session: String?,
        val op: String,
        val settings: Map<String, String>?,
        val deadlineMs: Long?,
        val args: JSONObject? = null,
        /** Present when Panel Assistant relays this request from the sidebar; absent for its own. */
        val origin: PanelAssistantRelayOrigin? = null,
        /** Some operations distinguish missing arguments from a malformed supplied value. */
        val argsMalformed: Boolean = false,
    ) : PanelAssistantSessionEvent

    data class Notification(
        val commandId: String,
        val session: String?,
        val deadlineMs: Long?,
        val notification: JSONObject?,
        val relayed: Boolean = false,
        val audio: Any? = null,
    ) : PanelAssistantSessionEvent

    /** A command event with no usable `command_id`: there is nothing to answer it with. */
    data object MalformedCommand : PanelAssistantSessionEvent

    /** Any other kind, which this build does not act on. */
    data class Ignored(val kind: String) : PanelAssistantSessionEvent
}

/** The result answering one `report_state` request, correlated by its parsed message id. */
internal sealed interface PanelAssistantReportResult {
    val id: Long

    /** Every observation in the batch was applied, except those [rejected] by channel with a code. */
    data class Acknowledged(override val id: Long, val rejected: Map<String, String>) : PanelAssistantReportResult

    data class Failed(override val id: Long, val code: String) : PanelAssistantReportResult
}

/**
 * Wire vocabulary for the native transport's handshake, bound by the protocol specification's
 * sections 5 and 6. Pure: every function here is a translation between JSON text and typed values,
 * so the owner's lifecycle can be tested without a socket.
 */
internal object PanelAssistantTransportProtocol {
    // Protocol 5 is the 1.0 protocol. Panel Assistant offers and installs a build only when its range
    // overlaps this one, so a Panel Assistant serving protocol 4 at most (0.9.0 and earlier) never
    // installs this build.
    const val PROTOCOL_MIN = 5
    const val PROTOCOL_MAX = 5
    const val COMMAND_HELLO = "panel_assistant/hello"
    const val COMMAND_REPORT_STATE = "panel_assistant/report_state"
    const val COMMAND_REPORT_LOG = "panel_assistant/report_log"
    /** One wake clip for Panel Assistant to store (section 29); offered as a top-level hello field, not a capability. */
    const val COMMAND_REPORT_WAKE_CLIP = "panel_assistant/report_wake_clip"
    const val COMMAND_COMMAND_RESULT = "panel_assistant/command_result"
    const val COMMAND_RESTART_NOTICE = "panel_assistant/restart_notice"
    const val COMMAND_REPORT_EVENT = "panel_assistant/report_event"
    /** A tap on a held notification card; Panel Assistant fires the Companion event from its own record. */
    const val COMMAND_NOTIFICATION_CALLBACK = "panel_assistant/notification_callback"
    /** The panel restates its presence request on its own session (protocol section 28.4). */
    const val COMMAND_PRESENCE = "panel_assistant/presence"

    /** The panel restates its lights request on its own session (protocol section 28 for presence, lights beside it). */
    const val COMMAND_LIGHTS = "panel_assistant/lights"
    /** Move this panel's own device to an existing Area, or to none. */
    const val COMMAND_AREA = "panel_assistant/area"
    /** An on-demand read of Home Assistant on the panel's own session (protocol section 28.5). */
    const val COMMAND_HA_READ = "panel_assistant/ha_read"
    /** Hand a rendered support report to Panel Assistant, which uploads it and answers the reference. */
    const val COMMAND_SEND_SUPPORT_REPORT = "panel_assistant/send_support_report"
    /** Entity filter evidence: the source one dashboard load starts from, then what that load read. */
    const val COMMAND_FILTER_CONTEXT = "panel_assistant/filter_context"
    const val COMMAND_FILTER_REPORT = "panel_assistant/filter_report"

    const val CAPABILITY_STATE = "state"
    const val CAPABILITY_LOGS = "logs"
    const val CAPABILITY_NOTIFICATIONS = "notifications_v2"
    /**
     * A same-HA `image`, Companion-style `actions` and `timeout` may ride an arrival, and taps answer as
     * notification_callback. Released integrations accept the ordinary sixteen-capability offer.
     * The optional entity-filter prototype adds one capability on its qualified integration.
     */
    const val CAPABILITY_NOTIFICATION_RICH = "notification_rich_v1"
    const val CAPABILITY_COMMANDS = "commands"
    const val CAPABILITY_APPROVAL = "approval"

    /** The panel is an Assist satellite on this session ([PanelAssistantVoice]). */
    const val CAPABILITY_VOICE = "voice"

    /** The integration renders the `media` channel. */
    const val CAPABILITY_MEDIA = "media"

    /**
     * The panel plays voice from Panel Assistant's Sendspin stream, in step with the other panels, carried
     * inside this session. Offered with the panel's client id in the hello's `voice_stream_session` object;
     * granting it makes the reply's `voice_stream_session` grant required.
     */
    const val CAPABILITY_VOICE_STREAM_SESSION = "voice_stream_session"

    /**
     * Panel Assistant reads this panel's health and status, and writes its settings, on the session
     * ([PanelAssistantManagement]) rather than by opening a connection back to it.
     */
    const val CAPABILITY_MANAGEMENT = "management"
    const val CAPABILITY_LOCAL_ADB = "local_adb"
    /** The `adb.cmd` op: fixed typed helper commands in place of root shell programs. Offered only with [CAPABILITY_LOCAL_ADB]. */
    const val CAPABILITY_LOCAL_ADB_COMMANDS = "local_adb_commands_v1"
    /**
     * Protocol section 20.4: the panel sends a relayed subscription's updates as `panel_assistant/ui_update`,
     * which a Panel Assistant granting it registers.
     */
    const val CAPABILITY_UI_SUBSCRIBE = "ui_subscribe"

    /** Protocol section 20.5: Panel Assistant keeps this panel's bundle, which the `bundle` op uploads. */
    const val CAPABILITY_UI_BUNDLE = "ui_bundle"

    /**
     * Panel Assistant needs no REST call to this panel once it manages it, so the owner's `rest_api` setting
     * decides whether a LAN peer may use the HTTP API ([io.panelassistant.android.Config.restApiOptionalGranted]).
     * Offered in place of `rest_retired`, which no Panel Assistant ever granted: released integrations refuse more
     * than 16 offers.
     */
    const val CAPABILITY_REST_API_OPTIONAL = "rest_api_optional"

    /**
     * The integration accepts observation state `unknown` with a `reason` (section 7). Without the grant the panel
     * sends a sensor with no reading as unavailable, since an older integration refuses the whole `report_state`.
     */
    const val CAPABILITY_UNKNOWN_STATE = "unknown_state"
    /**
     * The hello field offering [COMMAND_SEND_SUPPORT_REPORT], and the hello result field granting it, at
     * [SUPPORT_REPORT_VERSION]. Outside the capability list, which a released integration caps at 16.
     */
    const val SUPPORT_REPORT = "support_report"
    /**
     * The hello field saying this panel follows Panel Assistant's central voice settings (`settings.voice` in
     * `shared_settings.apply`), at [VOICE_CENTRAL_VERSION]. A field, not a capability: released integrations refuse
     * a hello offering more than 16 capabilities, and this app already offers 16.
     */
    const val VOICE_CENTRAL = "voice_central"
    const val VOICE_CENTRAL_VERSION = 1
    const val SUPPORT_REPORT_VERSION = 1
    const val COMMAND_UI_UPDATE = "panel_assistant/ui_update"
    const val MANAGE_BUNDLE = "bundle"
    const val MANAGE_SNAPSHOT = "snapshot"
    const val MANAGE_SETTINGS = "settings"
    /** Apply Panel Assistant's installation-wide shared settings (section 25.3). */
    const val MANAGE_SHARED_SETTINGS_APPLY = "shared_settings.apply"
    /**
     * Home Assistant moved this panel's device or changed its areas: `args.ha.area` carries the new Area facts,
     * which the panel runs through its own Area rule. An older Panel Assistant sends it with no value.
     */
    const val MANAGE_HA_AREA_REFRESH = "ha_area.refresh"
    /** Other Home Assistant facts changed: `args.ha` carries only the changed sections ([PanelAssistantHaFactsStore]). */
    const val MANAGE_HA_FACTS_UPDATE = "ha_facts.update"
    /** Panel Assistant's presence result for this panel changed: `args.presence` (protocol section 28.3). */
    const val MANAGE_PRESENCE_UPDATE = "presence.update"

    /** Panel Assistant's lights result for this panel changed: `args.lights`. */
    const val MANAGE_LIGHTS_UPDATE = "lights.update"
    /**
     * Give HOME back before removal: the one command Panel Assistant may send through the dispatcher's table,
     * where `POST /api/v1/hand-back-home` registers it under this name.
     */
    const val MANAGE_HAND_BACK_HOME = "hand_back_home"
    /**
     * The app's own boot id, uptime and HOME ([PanelAssistantRecoveryObservation]), so Panel Assistant's Shelly
     * recovery watch and helper restart need no ADB while the panel is connected. An older app answers
     * `unknown_command`.
     */
    const val MANAGE_RECOVERY_OBSERVE = "recovery.observe"

    const val OUTCOME_APPLIED = "applied"
    const val OUTCOME_SUPERSEDED = "superseded"
    const val OUTCOME_PENDING_APPROVAL = "pending_approval"
    const val OUTCOME_REFUSED = "refused"
    const val OUTCOME_FAILED = "failed"

    const val DEFAULT_DEADLINE_MS = 10_000L
    const val MAX_DEADLINE_MS = 60_000L

    const val SYNC_FULL_BEGIN = "full_begin"
    const val SYNC_DELTA = "delta"
    const val SYNC_FULL_END = "full_end"
    const val STATE_KNOWN = "known"
    const val STATE_UNAVAILABLE = "unavailable"
    /** A sensor with no reading, sent with its `reason` code only to a session granting [CAPABILITY_UNKNOWN_STATE]. */
    const val STATE_UNKNOWN = "unknown"

    const val CODE_UNKNOWN_COMMAND = "unknown_command"
    const val CODE_UNKNOWN_PANEL = "unknown_panel"
    const val CODE_PANEL_USER_MISMATCH = "panel_user_mismatch"
    const val CODE_INVALID_FORMAT = "invalid_format"
    const val CODE_SESSION_UNKNOWN = "session_unknown"

    /** The entry that held this panel was removed; the panel retries slowly until it is added again. */
    const val CODE_ENTRY_REMOVED = "entry_removed"

    const val REASON_SUPERSEDED = "superseded"

    /** The `session_closed` reasons that end this panel's account's right to connect; every other also ends a session that may return. */
    val REASONS_UNBOUND = setOf("user_removed", "binding_changed")

    /** Hello feature code (not a capability): Panel Assistant may send the `panels` roster in the `ha` facts. */
    const val FEATURE_HA_FACTS_PANELS = "ha_facts_panels_v1"


    /**
     * Capabilities a fully wired build serves. Advertising a capability it cannot serve would leave the
     * integration waiting.
     */
    val CAPABILITIES: List<String> =
        listOf(
            CAPABILITY_STATE,
            CAPABILITY_COMMANDS,
            CAPABILITY_APPROVAL,
            CAPABILITY_VOICE,
            CAPABILITY_MEDIA,
            CAPABILITY_VOICE_STREAM_SESSION,
            CAPABILITY_MANAGEMENT,
            CAPABILITY_LOCAL_ADB,
            CAPABILITY_LOCAL_ADB_COMMANDS,
            CAPABILITY_UI_SUBSCRIBE,
            CAPABILITY_UI_BUNDLE,
            CAPABILITY_REST_API_OPTIONAL,
            CAPABILITY_UNKNOWN_STATE,
            CAPABILITY_LOGS,
            CAPABILITY_NOTIFICATIONS,
            CAPABILITY_NOTIFICATION_RICH,
        )

    /**
     * The panel accepts the certificate its Home Assistant serves (`ha_trusted_certificates`) over the session's
     * `settings` command, so Panel Assistant delivers it there instead of trying the panel's own address first.
     */
    const val FEATURE_HA_TRUSTED_CERTIFICATES = "ha_trusted_certificates_v1"

    /** This app plays the camera a notification names on its card; Panel Assistant sends it to no other. */
    const val FEATURE_NOTIFICATION_CAMERA = "notification_camera_v1"

    /** This app counts down the Assist timers running for it; Panel Assistant sends them to no other. */
    const val FEATURE_VOICE_TIMERS = "voice_timers_v1"

    /** This app can wait, silent, while Panel Assistant picks which panel in the room answers a wake word. */
    const val FEATURE_WAKE_CLAIM = "wake_claim_v1"

    /** This app plays a voice sent to the camera's stream; Panel Assistant offers to talk to no other. */
    const val FEATURE_TALK_BACK = "talk_back_v1"

    /** This app's card for a notification with a `call` rings and can answer it; Panel Assistant rings no other. */
    const val FEATURE_CALLS = "calls_v1"

    /**
     * Every hello feature this build states: one list, so a new feature joins it rather than a second `features`.
     * Not in [CAPABILITIES]: every released Panel Assistant refuses a hello listing more than [MAX_CAPABILITIES],
     * and drops an unknown top-level hello field, so a feature here reaches a Panel Assistant that reads it and
     * costs nothing on one that does not.
     */
    val FEATURES: List<String> =
        listOf(
            FEATURE_HA_FACTS_PANELS, FEATURE_HA_TRUSTED_CERTIFICATES, FEATURE_NOTIFICATION_CAMERA, FEATURE_VOICE_TIMERS,
            FEATURE_WAKE_CLAIM, FEATURE_TALK_BACK, FEATURE_CALLS,
        )

    /**
     * Every command this app can send, wherever its sender lives. A command missing here fails
     * `ConnectionMessagesTest`, so [CONTRACT_DIGEST] cannot fall behind the messages.
     */
    internal val COMMANDS: List<String> = listOf(
        COMMAND_HELLO,
        COMMAND_REPORT_STATE,
        COMMAND_REPORT_EVENT,
        COMMAND_COMMAND_RESULT,
        COMMAND_RESTART_NOTICE,
        COMMAND_NOTIFICATION_CALLBACK,
        COMMAND_PRESENCE,
        COMMAND_LIGHTS,
        COMMAND_AREA,
        COMMAND_HA_READ,
        COMMAND_REPORT_LOG,
        COMMAND_REPORT_WAKE_CLIP,
        COMMAND_SEND_SUPPORT_REPORT,
        COMMAND_UI_UPDATE,
        COMMAND_FILTER_CONTEXT,
        COMMAND_FILTER_REPORT,
        PanelBleWire.COMMAND,
        PanelBleWire.COMMAND_GATT,
        PanelAssistantVoice.COMMAND_VOICE_CONFIGURATION,
        PanelAssistantVoice.COMMAND_VOICE_RUN,
        PanelAssistantVoice.COMMAND_VOICE_PLAYED,
        PanelAssistantVoice.COMMAND_BROADCAST_AUDIO,
        PanelAssistantVoiceStream.COMMAND_FRAME,
        PanelAssistantVoiceStream.COMMAND_READY,
        PanelAssistantVoiceStream.COMMAND_STOP,
        PanelAssistantVoiceStream.COMMAND_RESET,
        PanelAssistantVoiceStream.COMMAND_RESULT,
    )

    /**
     * Names what this build can say: its protocol range, commands, capabilities and features. Panel Assistant only
     * records it, for diagnostics. It covers the whole build, never the offer of one hello, so every fallback hello
     * carries the same value. Plain joined text, because JSON could be written differently on a panel and in a test.
     */
    val CONTRACT_DIGEST: String = MessageDigest.getInstance("SHA-256")
        .digest(
            listOf(
                "protocol $PROTOCOL_MIN-$PROTOCOL_MAX",
                "commands ${COMMANDS.joinToString(",")}",
                "capabilities ${(CAPABILITIES + PanelAssistantEntityFilterManagement.CAPABILITY).joinToString(",")}",
                "features ${FEATURES.joinToString(",")}",
            ).joinToString("\n").toByteArray(Charsets.UTF_8),
        )
        .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }

    private val CODE = Regex("^[a-z][a-z0-9_]{0,63}$")
    /** A management op: a code, or a REST path's name with `.` separators (section 20.3). */
    private val OP = Regex("^[a-z][a-z0-9_.]{0,63}$")
    private val COMMAND_ID = Regex("^[A-Za-z0-9_-]{1,64}$")
    private val VERSION = Regex("^[0-9A-Za-z][0-9A-Za-z.+-]{0,63}$")
    private val ENTRY_ID = Regex("^[0-9A-Za-z_-]{1,64}$")
    private val KEY_43 = Regex("^[A-Za-z0-9_-]{43}$")
    internal const val MAX_SESSION_TOKEN_CHARS = 64
    internal const val MAX_CAPABILITIES = 17
    private val NOTIFICATION_FIELDS = setOf("kind", "command_id", "session", "deadline_ms", "notification")

    fun hello(
        id: Long,
        identity: PanelAssistantHelloIdentity,
        capabilities: List<String> = emptyList(),
        channels: List<PanelAssistantChannelDescriptor> = emptyList(),
        unsupported: List<String> = emptyList(),
        addresses: List<String> = emptyList(),
        /** The panel's Sendspin client id, sent exactly when [capabilities] offers `voice_stream_session`. */
        voiceStreamClientId: String? = null,
        logs: JSONObject? = null,
        /** The shared-settings offer (section 25.1), sent only beside `management`. */
        sharedSettings: JSONObject? = null,
        /** The Bluetooth proxy offer (a top-level object, not a capability), sent only on BLE hardware. */
        bluetooth: JSONObject? = null,
        /** The presence offer (section 28.1, a top-level object), sent while Auto sleep uses Home Assistant presence. */
        presence: JSONObject? = null,
        restApiFallback: Boolean = true,
        notificationAudio: Boolean = false,
        readdSetupProof: String? = null,
        /** What Panel Assistant's screen view can do here (`view`, `control`); a top-level object, not a capability. */
        screenAccess: JSONObject? = null,
        /** Offer wake clips (section 29), a top-level field an older Panel Assistant drops. */
        wakeClips: Boolean = false,
        /** The lights offer (a top-level object beside `presence`), sent while Room lights count as presence is on. */
        lights: JSONObject? = null,
        /** This panel's usual restart times by reason; a top-level field an older Panel Assistant drops. */
        restartTimes: JSONObject? = null,
    ): String = JSONObject()
        .put("id", id)
        .put("type", COMMAND_HELLO)
        .put("protocol", JSONObject().put("min", PROTOCOL_MIN).put("max", PROTOCOL_MAX))
        .put("did", identity.did ?: JSONObject.NULL)
        .put("http_port", identity.httpPort)
        .put(
            "app",
            JSONObject().put("version", identity.appVersion).put("version_code", identity.appVersionCode)
                .apply { if (CAPABILITY_LOGS in capabilities) put("package", io.panelassistant.android.BuildConfig.APPLICATION_ID) },
        )
        .put("contract_digest", CONTRACT_DIGEST)
        .put("capabilities", JSONArray(capabilities))
        .put("features", JSONArray(FEATURES))
        .put("channels", JSONArray(channels.map { it.toJson() }))
        // Every session can carry a support report; the owner holds no other component for it.
        .put(SUPPORT_REPORT, JSONObject().put("version", SUPPORT_REPORT_VERSION))
        .apply { if (logs != null && CAPABILITY_LOGS in capabilities) put("logs", logs) }
        .apply { if (sharedSettings != null && CAPABILITY_MANAGEMENT in capabilities) put("shared_settings", sharedSettings) }
        .apply { if (CAPABILITY_MANAGEMENT in capabilities) put("managed_profiles", JSONObject().put("version", 1)) }
        // This panel follows each central group's settings in `shared_settings.apply`: `renderer_central`,
        // `system_central`, `bluetooth_central` and central voice (released Panel Assistant refuses more than sixteen capabilities).
        .apply {
            if (CAPABILITY_MANAGEMENT in capabilities) {
                CentralGroup.ALL.forEach { put(it.STATUS, 1) }
                put(VOICE_CENTRAL, VOICE_CENTRAL_VERSION)
            }
        }
        .apply { if (restApiFallback && CAPABILITY_REST_API_OPTIONAL in capabilities) put("rest_api_fallback", 1) }
        .apply { if (bluetooth != null) put("bluetooth", bluetooth) }
        .apply { if (presence != null) put("presence", presence) }
        .apply { if (lights != null) put("lights", lights) }
        .apply { if (screenAccess != null) put("screen_access", screenAccess) }
        .apply { if (wakeClips) put("wake_clips", 1) }
        .apply { if (restartTimes != null) put("restart_times", restartTimes) }
        .apply { if (notificationAudio && CAPABILITY_NOTIFICATION_RICH in capabilities) put("notification_audio", true) }
        .apply { if (addresses.isNotEmpty()) put("addresses", JSONArray(addresses)) }
        .apply { if (readdSetupProof != null) put("readd_setup_proof", readdSetupProof) }
        // An explicit statement that these channels cannot be served here, so the integration removes their
        // entities; a channel merely absent from both lists changes nothing. Omitted when empty.
        .apply { if (unsupported.isNotEmpty()) put("unsupported", JSONArray(unsupported)) }
        .apply {
            if (voiceStreamClientId != null && CAPABILITY_VOICE_STREAM_SESSION in capabilities) {
                put("voice_stream_session", JSONObject().put("client_id", voiceStreamClientId).put("speaker_ready", true).put("playback_receipt", true))
            }
        }
        .toString()

    fun reportState(id: Long, session: String, sync: String, observations: JSONArray): String = JSONObject()
        .put("id", id)
        .put("type", COMMAND_REPORT_STATE)
        .put("session", session)
        .put("sync", sync)
        .put("observations", observations)
        .toString()

    /**
     * One transient event; Home Assistant counts each [eventId] once per session, so ids only grow. A gesture
     * also names the [action] the panel resolved it to, which is the one Panel Assistant runs.
     */
    fun reportEvent(id: Long, session: String, channel: String, eventId: Long, eventType: String, action: String? = null): String =
        JSONObject().put("id", id).put("type", COMMAND_REPORT_EVENT).put("session", session)
            .put("channel", channel).put("event_id", eventId).put("event_type", eventType)
            .apply { if (action != null) put("action", action) }.toString()

    fun restartNotice(id: Long, session: String, scope: String, reason: String, expectedBackMs: Long): String =
        JSONObject().put("id", id).put("type", COMMAND_RESTART_NOTICE).put("session", session)
            .put("scope", scope).put("reason", reason).put("expected_back_ms", expectedBackMs).toString()

    /**
     * Interpret a result frame as a `report_state` answer; null for any frame that is not a result. The
     * caller decides whether its id names an outstanding request. A per-observation rejection whose
     * channel or code is malformed is dropped: it cannot name a channel this panel sent.
     */
    fun reportResult(frame: JSONObject): PanelAssistantReportResult? {
        if (frame.optString("type") != "result") return null
        val id = messageId(frame) ?: return null
        if (frame.opt("success") != true) {
            val code = frame.optJSONObject("error")?.opt("code") as? String
            return PanelAssistantReportResult.Failed(id, code?.takeIf(CODE::matches) ?: CODE_INVALID_FORMAT)
        }
        val rejected = LinkedHashMap<String, String>()
        val list = frame.optJSONObject("result")?.optJSONArray("rejected")
        if (list != null) {
            for (index in 0 until list.length()) {
                val item = list.optJSONObject(index) ?: continue
                val channel = (item.opt("channel") as? String)?.takeIf(CODE::matches) ?: continue
                rejected[channel] = (item.opt("code") as? String)?.takeIf(CODE::matches) ?: CODE_INVALID_FORMAT
            }
        }
        return PanelAssistantReportResult.Acknowledged(id, rejected)
    }

    /** The one final (or `pending_approval` interim) answer to a delivered command or management request. */
    fun commandResult(
        id: Long,
        session: String,
        commandId: String,
        outcome: String,
        code: String?,
        result: Any? = null,
        /** A relayed request's answer also carries what the `/ui` frame carries: the route's status, headers, interim. */
        extra: JSONObject? = null,
    ): String =
        JSONObject()
            .put("id", id)
            .put("type", COMMAND_COMMAND_RESULT)
            .put("session", session)
            .put("command_id", commandId)
            .put("outcome", outcome)
            .apply { if (code != null) put("code", code) }
            .apply { if (result != null) put("result", result) }
            .apply { extra?.keys()?.forEach { key -> put(key, extra.get(key)) } }
            .toString()

    /** One tap on a held notification card: the item, a per-tap token, and the action unless it was cleared. */
    fun notificationCallback(id: Long, session: String, callback: PanelNotificationCallback): String =
        JSONObject()
            .put("id", id)
            .put("type", COMMAND_NOTIFICATION_CALLBACK)
            .put("session", session)
            .put("notification_id", callback.notificationId)
            .put("tap", callback.tap)
            .put("event", if (callback.action == null) "cleared" else "action")
            .apply { callback.action?.let { put("action", it) } }
            .toString()

    /** One relayed subscription's update (protocol section 20.4): the `/ui` frame's update with `type` and `session`. */
    fun uiUpdate(id: Long, session: String, update: JSONObject): String =
        JSONObject(update.toString()).put("id", id).put("type", COMMAND_UI_UPDATE).put("session", session).toString()

    fun sendSupportReport(id: Long, session: String, report: String): String =
        JSONObject().put("id", id).put("type", COMMAND_SEND_SUPPORT_REPORT).put("session", session)
            .put("report", report).toString()

    /** The `PA-` reference a `send_support_report` result carries, or null for an error or any other answer. */
    fun supportReportReference(frame: JSONObject): String? {
        if (frame.optString("type") != "result" || frame.opt("success") != true) return null
        return (frame.optJSONObject("result")?.opt("id") as? String)?.takeIf(SUPPORT_REPORT_REFERENCE::matches)
    }

    private val SUPPORT_REPORT_REFERENCE = Regex("^PA-[1-9][0-9]{5}$")

    fun ping(id: Long): String = JSONObject().put("id", id).put("type", "ping").toString()

    /**
     * The message id a frame answers, parsed rather than matched as text: a substring test for
     * `"id":1` also matches 10 and above. Null for a frame with no integral id.
     */
    fun messageId(frame: JSONObject): Long? = when (val id = frame.opt("id")) {
        is Int -> id.toLong()
        is Long -> id
        else -> null
    }

    /**
     * Interpret the result frame answering the `hello` sent as [helloId]. Null means the frame is not
     * that result. A success result whose body breaks the contract is a protocol failure, reported
     * as an exception so the caller retries rather than holding a session it cannot describe.
     */
    private fun updatePolicy(result: JSONObject, protocol: Int): PanelAssistantUpdatePolicy? {
        if (!result.has("update_policy")) return null // An older PA can connect, but cannot admit updates.
        val policy = result.optJSONObject("update_policy")
            ?: throw PanelAssistantProtocolException("hello update policy is not an object")
        val low = policy.opt("protocolMin") as? Int
        val high = policy.opt("protocolMax") as? Int
        val prerelease = policy.opt("prerelease") as? Boolean
        if (low == null || high == null || low < 1 || high < low || protocol !in low..high || prerelease == null) {
            throw PanelAssistantProtocolException("hello update policy is malformed")
        }
        return PanelAssistantUpdatePolicy(low, high, prerelease)
    }

    fun helloOutcome(
        frame: JSONObject,
        helloId: Long,
        offered: List<String> = CAPABILITIES,
        restApiFallback: Boolean = true,
        notificationAudioOffered: Boolean = false,
    ): PanelAssistantHelloOutcome? {
        if (frame.optString("type") != "result" || messageId(frame) != helloId) return null
        if (frame.opt("success") != true) {
            val code = frame.optJSONObject("error")?.opt("code") as? String
            return PanelAssistantHelloOutcome.Refused(code?.takeIf(CODE::matches) ?: CODE_INVALID_FORMAT)
        }
        val result = frame.optJSONObject("result") ?: throw PanelAssistantProtocolException("hello result has no body")
        val protocol = result.opt("protocol") as? Int
        if (protocol == null || protocol !in PROTOCOL_MIN..PROTOCOL_MAX) {
            throw PanelAssistantProtocolException("hello result names an unoffered protocol")
        }
        val token = result.opt("session") as? String
        if (token.isNullOrEmpty() || token.length > MAX_SESSION_TOKEN_CHARS) {
            throw PanelAssistantProtocolException("hello result has no usable session")
        }
        val capabilityArray = result.optJSONArray("capabilities")
            ?: throw PanelAssistantProtocolException("hello result has no capabilities")
        if (capabilityArray.length() > MAX_CAPABILITIES) {
            throw PanelAssistantProtocolException("hello result lists too many capabilities")
        }
        val capabilities = (0 until capabilityArray.length()).map { index ->
            (capabilityArray.opt(index) as? String)?.takeIf(CODE::matches)
                ?: throw PanelAssistantProtocolException("hello result has a malformed capability")
        }
        if (!offered.containsAll(capabilities)) {
            throw PanelAssistantProtocolException("hello result grants a capability the panel did not offer")
        }
        val integrationVersion = (result.optJSONObject("integration")?.opt("version") as? String)
            ?.takeIf(VERSION::matches)
            ?: throw PanelAssistantProtocolException("hello result has no integration version")
        val voiceStream = if (CAPABILITY_VOICE_STREAM_SESSION in capabilities) {
            voiceStreamGrant(result.optJSONObject("voice_stream_session"))
                ?: throw PanelAssistantProtocolException("hello result grants voice_stream_session without a usable grant")
        } else {
            null
        }
        val entryId = (result.opt("entry_id") as? String)?.takeIf(ENTRY_ID::matches)
        val restApiFallbackKey = (result.opt("rest_api_fallback_key") as? String)
            ?.takeIf { restApiFallback && CAPABILITY_REST_API_OPTIONAL in capabilities }
            ?.takeIf(PanelAssistantRestApiFallbackKey::hasWireShape)
        // Older integrations already grant local_adb and REST fallback. Releasing the lease also requires
        // an explicit confirmation that the integration can use that pairing to deliver certificates.
        val haCertificateRecovery = result.opt("ha_certificate_recovery") == true &&
            CAPABILITY_LOCAL_ADB in capabilities && entryId != null &&
            restApiFallbackKey?.let(PanelAssistantRestApiFallbackKey::decode) != null
        return PanelAssistantHelloOutcome.Accepted(
            PanelAssistantSession(protocol, token, capabilities, integrationVersion,
                io.panelassistant.android.HaConnectionAdvertisement.parse(result.optJSONObject("connection")),
                lifecycleNotice(result.optJSONObject("lifecycle")),
                updatePolicy(result, protocol),
                voiceStream,
                entryId,
                (result.opt("expected_entity_count") as? Int)?.takeIf { it > 0 },
                if (CAPABILITY_LOGS in capabilities) logsGrant(result.optJSONObject("logs")) else null,
                if (CAPABILITY_LOGS in capabilities) result.optJSONObject("logs")?.let { logs ->
                    (logs.opt("stream") as? String)?.takeIf { logs.opt("reliable") == 1 && it.matches(Regex("[0-9a-f]{32}")) }
                } else null,
                result.optJSONObject("ha"),
                PanelBleWire.granted(result),
                result.optJSONObject("presence"),
                result.has("presence"),
                voiceRunPipeline = CAPABILITY_VOICE in capabilities && result.opt("voice_run_pipeline") == true,
                broadcastAudio = CAPABILITY_VOICE in capabilities && result.opt("broadcast_audio") == true,
                areaCommand = result.opt("area_command") == true,
                restApiFallbackKey = restApiFallbackKey,
                bluetoothConnections = PanelBleWire.connectionsGranted(result),
                notificationAudio = notificationAudioOffered && CAPABILITY_NOTIFICATIONS in capabilities &&
                    CAPABILITY_NOTIFICATION_RICH in capabilities,
                managedProfiles = result.optJSONObject("managed_profiles")?.opt("version") == 1,
                supportReport = result.optJSONObject(SUPPORT_REPORT)?.opt("version") == SUPPORT_REPORT_VERSION,
                wakeClips = result.opt("wake_clips") == 1,
                haCertificateRecovery = haCertificateRecovery,
                lights = result.optJSONObject("lights"),
                lightsReplied = result.has("lights")),
        )
    }

    internal fun logsGrant(grant: JSONObject?): Map<String, Int> {
        val sources = grant?.optJSONObject("sources")
            ?: throw PanelAssistantProtocolException("hello result grants logs without usable sources")
        val parsed = LinkedHashMap<String, Int>()
        for (source in sources.keys()) {
            val priority = sources.opt(source) as? Int
            if (source !in setOf("app", "system") || priority == null || priority !in 2..7) {
                throw PanelAssistantProtocolException("hello log source grant is malformed")
            }
            parsed[source] = priority
        }
        return parsed
    }

    private fun voiceStreamGrant(grant: JSONObject?): PanelAssistantVoiceStreamGrant? {
        val serverId = (grant?.opt("server_id") as? String)?.takeIf(KEY_43::matches) ?: return null
        val psk = (grant.opt("psk") as? String)?.takeIf(KEY_43::matches) ?: return null
        // Forty-three base64url characters are exactly 32 bytes, as a Sendspin key and PSK are.
        val bytes = runCatching { java.util.Base64.getUrlDecoder().decode(psk) }.getOrNull() ?: return null
        if (runCatching { java.util.Base64.getUrlDecoder().decode(serverId) }.isFailure) return null
        return PanelAssistantVoiceStreamGrant(
            serverId, bytes,
            speakerReady = grant.opt("speaker_ready") == true,
            playbackReceipt = grant.opt("playback_receipt") == true,
        )
    }

    /** Interpret an event on the `hello` subscription [helloId]; null for any other frame. */
    fun sessionEvent(frame: JSONObject, helloId: Long): PanelAssistantSessionEvent? {
        if (frame.optString("type") != "event" || messageId(frame) != helloId) return null
        val event = frame.optJSONObject("event") ?: return PanelAssistantSessionEvent.Ignored("")
        val kind = (event.opt("kind") as? String)?.takeIf(CODE::matches).orEmpty()
        if (kind == "command") return command(event)
        if (kind == "manage") return manage(event)
        if (kind == "notification") {
            val commandId = (event.opt("command_id") as? String)?.takeIf(COMMAND_ID::matches)
                ?: return PanelAssistantSessionEvent.MalformedCommand
            val withoutAudio = if (event.has("audio")) JSONObject().apply {
                NOTIFICATION_FIELDS.forEach { key -> putOpt(key, event.opt(key)) }
            } else event
            val visual = event.optJSONObject("notification")?.takeIf {
                event.keys().asSequence().all { it in NOTIFICATION_FIELDS || it == "audio" } &&
                    withoutAudio.toString().toByteArray(Charsets.UTF_8).size <= 16 * 1024
            }
            return PanelAssistantSessionEvent.Notification(
                commandId, event.opt("session") as? String, deadline(event), visual, event.has("origin"), event.opt("audio"),
            )
        }
        if (kind == "lifecycle") return lifecycleNotice(event)?.let { PanelAssistantSessionEvent.Lifecycle(it) }
            ?: PanelAssistantSessionEvent.Ignored(kind)
        if (kind != "session_closed") return PanelAssistantSessionEvent.Ignored(kind)
        val reason = (event.opt("reason") as? String)?.takeIf(CODE::matches).orEmpty()
        return PanelAssistantSessionEvent.Closed(reason)
    }

    /** Optional additive evidence: a malformed or future notice never rejects an otherwise valid session. */
    private fun lifecycleNotice(body: JSONObject?): HaLifecycleNotice? {
        if (body == null) return null
        val phase = when (body.opt("phase")) {
            "shutting_down" -> HaLifecyclePhase.SHUTTING_DOWN
            "starting" -> HaLifecyclePhase.STARTING
            "ready" -> HaLifecyclePhase.READY
            else -> return null
        }
        val reason = when (body.opt("reason")) {
            "restart" -> HaLifecycleReason.RESTART
            "host_reboot" -> HaLifecycleReason.HOST_REBOOT
            "core_update" -> HaLifecycleReason.CORE_UPDATE
            "unknown" -> HaLifecycleReason.UNKNOWN
            else -> return null
        }
        fun duration(key: String): Long? = when (val raw = body.opt(key)) {
            is Int -> raw.toLong()
            is Long -> raw
            else -> null
        }
        val elapsed = duration("elapsed_ms")
        val expected = duration("expected_ms")
        if (!body.has("elapsed_ms") || !body.has("expected_ms")) return null
        if ((body.opt("elapsed_ms") !== JSONObject.NULL && elapsed == null) ||
            (body.opt("expected_ms") !== JSONObject.NULL && expected == null) ||
            (elapsed != null && elapsed < 0) || (expected != null && expected <= 0)) return null
        val integrations = if (phase != HaLifecyclePhase.STARTING) emptyList()
            else startingIntegrationNames(body.optJSONArray("starting_integrations")).orEmpty()
        val phases = body.optJSONArray("usual_phases_ms")?.let { times ->
            restartPhases(List(times.length()) { index -> times.opt(index).let { (it as? Int)?.toLong() ?: it as? Long } })
        }
        return HaLifecycleNotice(phase, reason, elapsed, expected, integrations, phases)
    }

    private fun deadline(event: JSONObject): Long? = when (val raw = event.opt("deadline_ms")) {
        null -> DEFAULT_DEADLINE_MS
        is Int -> raw.toLong().takeIf { it in 1..MAX_DEADLINE_MS }
        is Long -> raw.takeIf { it in 1..MAX_DEADLINE_MS }
        else -> null
    }

    private fun command(event: JSONObject): PanelAssistantSessionEvent {
        val commandId = (event.opt("command_id") as? String)?.takeIf(COMMAND_ID::matches)
            ?: return PanelAssistantSessionEvent.MalformedCommand
        return PanelAssistantSessionEvent.Command(
            commandId = commandId,
            session = event.opt("session") as? String,
            channel = (event.opt("channel") as? String)?.takeIf(CODE::matches),
            value = if (event.has("value")) event.opt("value") else null,
            deadlineMs = deadline(event),
            origin = relayOrigin(event),
        )
    }

    private fun relayOrigin(event: JSONObject): PanelAssistantRelayOrigin? {
        if (!event.has("origin")) return null
        val origin = event.optJSONObject("origin")
        return PanelAssistantRelayOrigin(
            (origin?.opt("user") as? String)?.takeIf(COMMAND_ID::matches),
            (origin?.opt("connection") as? String)?.takeIf(COMMAND_ID::matches),
        )
    }

    private fun manage(event: JSONObject): PanelAssistantSessionEvent {
        val commandId = (event.opt("command_id") as? String)?.takeIf(COMMAND_ID::matches)
            ?: return PanelAssistantSessionEvent.MalformedCommand
        val settings = event.optJSONObject("settings")?.let { json ->
            json.keys().asSequence().associateWith { key -> json.opt(key) as? String ?: return@let null }
        }
        val op = (event.opt("op") as? String)?.takeIf(OP::matches).orEmpty()
        return PanelAssistantSessionEvent.Manage(
            commandId = commandId,
            session = event.opt("session") as? String,
            op = op,
            settings = settings,
            deadlineMs = deadline(event),
            args = if (op == "webview.install") webViewInstallArgs(event) else event.optJSONObject("args"),
            origin = relayOrigin(event),
            argsMalformed = op in setOf(
                "entity_filter.apply",
                "entity_filter.release",
                "adb.prepare",
                "adb.release",
                PanelLocalAccountManagement.PROBE,
                PanelLocalAccountManagement.OFFER,
            ) && event.has("args") && event.opt("args") !is JSONObject,
        )
    }

    /** Panel Assistant 1.0.0 sent `webview.install`'s request fields at the event's top level, not in `args`. */
    private fun webViewInstallArgs(event: JSONObject): JSONObject? {
        val args = event.optJSONObject("args")
        val lifted = listOf("request_id", "artifact_sha256").filter { args?.has(it) != true && event.opt(it) is String }
        if (lifted.isEmpty()) return args
        return JSONObject(args?.toString() ?: "{}").also { copy -> lifted.forEach { copy.put(it, event.getString(it)) } }
    }
}

internal class PanelAssistantProtocolException(message: String) : RuntimeException(message)
