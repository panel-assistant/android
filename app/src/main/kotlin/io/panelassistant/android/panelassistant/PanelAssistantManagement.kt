package io.panelassistant.android.panelassistant

import io.panelassistant.android.HaConnectionRoute
import io.panelassistant.android.bluetooth.PanelGattHub
import io.panelassistant.android.gesture.PanelGestures
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.util.InstallProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.json.JSONObject

/** The `/health` line and the status body for Panel Assistant's authenticated session. */
internal data class PanelAssistantManagementSnapshot(val health: String, val status: String)

/** Runs a final reclaim action before its requesting session or credential can be retired. */
internal fun interface BackupReclaimAdmission {
    fun run(action: () -> String?): String?
}

/** What the panel serves when Panel Assistant manages it over its own session. */
internal interface PanelAssistantManagement {
    val localAdb: PanelAssistantLocalAdb? get() = null
    val entityFilters: PanelAssistantEntityFilterManagement? get() = null

    suspend fun snapshot(): PanelAssistantManagementSnapshot

    /**
     * Apply [settings] through the panel's own settings store; null when applied, else an outcome code.
     * [admit] is asked once the store's locks are held, just before the commit: a request whose session ended
     * or whose deadline passed while it queued commits nothing.
     */
    suspend fun applySettings(settings: Map<String, String>, admit: () -> Boolean): String?

    /**
     * Run the request named [op] with [args], a name per REST path (protocol section 20.3); null when this
     * build serves no such name.
     */
    suspend fun request(op: String, args: JSONObject): PanelAssistantManageReply?

    suspend fun reclaimRequest(
        op: String, args: JSONObject, authenticated: HaApiSession, admit: BackupReclaimAdmission,
    ): PanelAssistantManageReply? = null

    suspend fun managedProfileRequest(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply? = null

    /**
     * Store the Home Assistant facts a push on session [session] states (`ha_area.refresh`, `ha_facts.update`,
     * `presence.update`, `lights.update`);
     * [admit] is asked inside the commit. Returns the sections stored, empty when refused.
     */
    fun storeHaFacts(op: String, args: JSONObject, session: String, admit: () -> Boolean): Set<String> = emptySet()

    /** The dispatcher a sidebar-relayed request enters, as a `/ui` frame does (protocol section 20.2); null while none runs. */
    fun door(): io.panelassistant.android.ManageDoor? = null

    val localAccount: PanelLocalAccountManagement? get() = null

    /** Bluetooth connections through this panel; null on a panel without BLE hardware. */
    val bluetoothConnections: PanelGattHub? get() = null

    /** The central renderer values may have changed: bring this panel to them (never blocks the caller). */
    fun rendererFleetChanged() {}

    /** Where a relayed request's bodies move (section 20.5); null moves none. */
    val blobs: PanelAssistantBlobs? get() = null

    companion object {
        fun of(
            read: suspend () -> PanelAssistantManagementSnapshot,
            write: suspend (Map<String, String>, () -> Boolean) -> String?,
            door: () -> io.panelassistant.android.ManageDoor? = { null },
            blobs: PanelAssistantBlobs? = null,
            localAdb: PanelAssistantLocalAdb? = null,
            managedProfiles: suspend (String, JSONObject, () -> Boolean) -> PanelAssistantManageReply? = { _, _, _ -> null },
            haFacts: (String, JSONObject, String, () -> Boolean) -> Set<String> = { _, _, _, _ -> emptySet() },
            entityFilters: PanelAssistantEntityFilterManagement? = null,
            reclaim: suspend (String, JSONObject, HaApiSession, BackupReclaimAdmission) -> PanelAssistantManageReply? = { _, _, _, _ -> null },
            localAccount: PanelLocalAccountManagement? = null,
            onRendererFleet: () -> Unit = {},
            bluetoothConnections: PanelGattHub? = null,
            serve: suspend (String, JSONObject) -> PanelAssistantManageReply? = { _, _ -> null },
        ): PanelAssistantManagement = object : PanelAssistantManagement {
            override fun rendererFleetChanged() = onRendererFleet()
            override val localAdb = localAdb
            override val entityFilters = entityFilters
            override val localAccount = localAccount
            override val bluetoothConnections = bluetoothConnections
            override suspend fun snapshot() = read()

            override suspend fun applySettings(settings: Map<String, String>, admit: () -> Boolean) = write(settings, admit)

            override suspend fun request(op: String, args: JSONObject) = serve(op, args)

            override suspend fun reclaimRequest(
                op: String, args: JSONObject, authenticated: HaApiSession, admit: BackupReclaimAdmission,
            ) = reclaim(op, args, authenticated, admit)

            override suspend fun managedProfileRequest(op: String, args: JSONObject, admit: () -> Boolean) = managedProfiles(op, args, admit)

            override fun storeHaFacts(op: String, args: JSONObject, session: String, admit: () -> Boolean) =
                haFacts(op, args, session, admit)

            override fun door() = door()

            override val blobs: PanelAssistantBlobs? = blobs
        }
    }
}

/** A named request's final answer: its outcome, the refusal code, and the result body. */
/** [result] is the body a route returns (protocol section 20.2): a JSON object or array, a string for text, or null. */
internal data class PanelAssistantManageReply(val outcome: String, val code: String?, val result: Any?)

/**
 * The settings Panel Assistant may write over the session, and the order they are checked in.
 *
 * The list is a security boundary: the session reaches the settings store without an HTTP request, so
 * a key belongs here only when Panel Assistant owns that setting (each entry says why).
 */
internal object PanelAssistantManagedSettings {
    // voice_enabled: enabling the panel's Assist satellite entity in Home Assistant turns voice on.
    // friendly_name: renaming the panel's device in Home Assistant renames the panel.
    // renderer_own_clear, system_own_clear, bluetooth_own_clear: Reset on a panel that differs in Panel Assistant's
    // Built-in renderer, System or Bluetooth card names one central setting of that group, and the panel follows
    // All panels for it again (CentralGroup).
    // ha_trusted_certificates: the certificate the bound Home Assistant serves, which Panel Assistant reads from
    // its own Core; the session is the one door that may always change it (HaTrustedCertificatesAdmission).
    // gesture_override_clear: Reset on a panel that differs in Panel Assistant's Gestures card names one trigger,
    // and the panel removes it from its own gesture choices, so that gesture follows All panels again.
    const val CLEAR_GESTURE_OVERRIDE = "gesture_override_clear"
    val KEYS: Set<String> = setOf(
        "voice_enabled", "voice_wake_words", "friendly_name", CLEAR_GESTURE_OVERRIDE,
        io.panelassistant.android.security.HaServerTrust.SETTING_KEY,
    ) + CentralGroup.ALL.map { it.CLEAR_OWN }

    /**
     * A Reset turned away by another commit holding the settings store wakes when that commit lets the store go
     * ([InstallProgress.releases]); this is only its fallback, for a refusal no release ends.
     */
    private const val CLEAR_FALLBACK_MS = 1_000L

    /**
     * [validate] is the Configure page's own admission, returning the normalized values or null when it
     * refuses them; [commit] is the store's accepted-settings commit, returning whether it applied, and asks
     * [admit] at its own commit boundary, under the store's lock. [ownGestures] reads this panel's own gesture
     * choices as stored.
     */
    suspend fun apply(
        settings: Map<String, String>,
        admit: () -> Boolean,
        validate: (Map<String, String>) -> Map<String, String>?,
        commit: suspend (Map<String, String>, () -> Boolean) -> Boolean,
        ownGestures: () -> String = { "" },
        /** Remove one key from the panel's own choices in its central group and follow All panels for it; null when done. */
        clearRendererOwn: suspend (String, () -> Boolean) -> String? = { _, _ -> PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE },
        /** The keys of [settings] Panel Assistant's central voice record holds and this write would change. */
        centrallyManaged: (Map<String, String>) -> List<String> = { emptyList() },
    ): String? {
        if (settings.isEmpty() || !KEYS.containsAll(settings.keys)) return PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE
        settings[CLEAR_GESTURE_OVERRIDE]?.let { trigger ->
            if (settings.size != 1) return PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE
            if (trigger !in PanelGestures.TRIGGERS) return PanelAssistantCommandProcessor.CODE_INVALID_VALUE
            return clearGesture(trigger, admit, validate, commit, ownGestures)
        }
        for (group in CentralGroup.ALL) {
            val key = settings[group.CLEAR_OWN] ?: continue
            if (settings.size != 1) return PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE
            if (key !in group.KEYS) return PanelAssistantCommandProcessor.CODE_INVALID_VALUE
            return clearRendererOwn(key, admit)
        }
        val accepted = validate(settings) ?: return PanelAssistantCommandProcessor.CODE_INVALID_VALUE
        if (centrallyManaged(accepted).isNotEmpty()) return io.panelassistant.android.assist.CentralVoice.CODE_MANAGED_CENTRALLY
        return when {
            commit(accepted, admit) -> null
            !admit() -> PanelAssistantCommandProcessor.CODE_EXPIRED
            else -> PanelAssistantCommandProcessor.CODE_FAILED
        }
    }

    /**
     * Remove [trigger] from the panel's own choices. The commit goes ahead only if those choices are still the
     * ones read, checked under the store's lock, so two Resets, or a Reset beside an edit on the panel, never
     * write back a map that drops the other change. A commit that did not apply (the choices changed, or another
     * commit, such as a second Reset or a Restore preview, held the store) is read and tried again, at once or as
     * soon as the store is let go, for as long as [admit] holds: the request's own deadline and session.
     */
    private suspend fun clearGesture(
        trigger: String,
        admit: () -> Boolean,
        validate: (Map<String, String>) -> Map<String, String>?,
        commit: suspend (Map<String, String>, () -> Boolean) -> Boolean,
        ownGestures: () -> String,
    ): String? {
        while (true) {
            // Taken before the attempt, so a release between the refusal and the wait still wakes it.
            val releases = InstallProgress.releases.value
            val read = ownGestures()
            val own = PanelGestures.fromJson(read)
            // Already gone (perhaps another writer's doing): done, if this request is still admitted to say so.
            if (trigger !in own) return if (admit()) null else PanelAssistantCommandProcessor.CODE_EXPIRED
            val accepted = validate(mapOf(PanelGestures.OVERRIDES_KEY to PanelGestures.toJson(own - trigger)))
                ?: return PanelAssistantCommandProcessor.CODE_INVALID_VALUE
            if (commit(accepted) { admit() && ownGestures() == read }) return null
            if (!admit()) return PanelAssistantCommandProcessor.CODE_EXPIRED
            // The choices changed under it: read them again now. Otherwise the store was held: wait for its release.
            if (ownGestures() != read) continue
            kotlinx.coroutines.withTimeoutOrNull(CLEAR_FALLBACK_MS) { InstallProgress.releases.first { it != releases } }
        }
    }
}

/**
 * One session's management requests: the session check, duplicate suppression and deadline that commands
 * use, answered with a `command_result` whose `result` carries what a snapshot read.
 *
 * A request or command the sidebar relays (it carries an `origin`) runs instead as that browser's Home Assistant
 * user, through the same [io.panelassistant.android.http.UiFrames] handling as a `/ui` frame, one per relay
 * connection; its answers carry the frame's `status`, `headers` and `interim`, its subscription updates leave as
 * `panel_assistant/ui_update`, and every relayed connection closes with the session.
 *
 * [onRequest] and [next] are called only by the session coroutine. Each request runs as a child of
 * [parent] until [close], which the session calls as it ends, so no request outlives its session;
 * completion arrives on another thread, under [lock].
 */
internal class PanelAssistantManagementRequests(
    parent: CoroutineScope,
    private val management: PanelAssistantManagement,
    private val session: PanelAssistantSession,
    private val monotonicMillis: () -> Long,
    private val maxRemembered: Int = 64,
    private val sharedSettings: PanelAssistantSharedSettingsStore? = null,
    private val logs: PanelAssistantLogs? = null,
    private val onEntityFilterApplied: () -> Unit = {},
    private val reclaimSession: HaApiSession? = null,
    private val reclaimOwner: BackupReclaimAdmission = BackupReclaimAdmission { it() },
    private val route: HaConnectionRoute? = null,
    private val isSessionCurrent: () -> Boolean = { true },
) {
    /** The log grant this session opened; a late request never changes a later session's grant. */
    private val logLease = logs?.lease()
    private val entityFilterBinding = management.entityFilters?.captureSession(session)
    /**
     * Shared-settings applies in the order the session received them (section 25.3): each takes a ticket when
     * received, and one whose worker runs after a later ticket's answers `superseded` and changes nothing, so
     * concurrent workers can never leave the panel on an older revision than Panel Assistant recorded.
     */
    private var sharedSettingsReceived = 0L
    private var sharedSettingsRan = 0L
    val wake = Channel<Unit>(Channel.CONFLATED)
    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)

    private class Answer(
        val commandId: String,
        val outcome: String,
        val code: String?,
        val result: Any?,
        val entityFilterApplied: Boolean = false,
    )

    /** [after] preserves the relay's existing message-build completion. A subscription update that [live] no longer admits is dropped as it leaves. */
    private class Outgoing(
        val after: () -> Unit = {},
        val entityFilterApplied: Boolean = false,
        val live: (() -> Boolean)? = null,
        val build: (Long) -> String,
    )

    private val lock = Any()
    @Volatile private var closed = false
    /** Answers by command ID, kept for repeats; a running request maps to null. */
    private val answers = LinkedHashMap<String, Answer?>()
    private val outbox = ArrayDeque<Outgoing>()
    /** The sole sender can have only one management frame between [next] and [onSent]. */
    private var entityFilterAppliedMessageId: Long? = null
    /** The relay connections this session carries, by user and connection. */
    private val relays = HashMap<String, Relay>()

    private fun enqueue(outgoing: Outgoing) {
        synchronized(lock) { outbox.addLast(outgoing) }
        wake.trySend(Unit)
    }

    /** This session's Bluetooth connections. Its reports share the answers' queue, so neither overtakes the other. */
    private val bluetoothConnections = management.bluetoothConnections?.takeIf { session.bluetoothConnections }?.open { connections ->
        enqueue(Outgoing { id ->
            connections.report().put("id", id).put("type", PanelBleWire.COMMAND_GATT).put("session", session.token).toString()
        })
    }

    private fun enqueue(answer: Answer) = enqueue(Outgoing(entityFilterApplied = answer.entityFilterApplied) { id ->
        PanelAssistantTransportProtocol.commandResult(id, session.token, answer.commandId, answer.outcome, answer.code, answer.result)
    })

    fun onRequest(event: PanelAssistantSessionEvent.Manage) {
        if ((event.op.startsWith("adb.") || event.op.startsWith("local_account.") || event.op in PanelBleWire.GATT_OPERATIONS ||
                event.op == PanelAssistantEntityFilterManagement.APPLY ||
                event.op == PanelAssistantEntityFilterManagement.RELEASE) && event.origin != null) {
            if (event.session == session.token) enqueue(Answer(event.commandId, "refused", "not_commandable", null))
            return
        }
        if (event.origin != null) {
            return relay(event.session, event.commandId, event.origin) {
                JSONObject().put("kind", "manage").put("command_id", event.commandId).put("op", event.op)
                    .put("args", event.args ?: JSONObject())
            }
        }
        val receivedAt = monotonicMillis()
        synchronized(lock) {
            // A request for another session is a replay of an old one: nothing may run it.
            if (event.session != session.token) return
            if (answers.containsKey(event.commandId)) {
                answers[event.commandId]?.let { enqueue(it) }
                return
            }
            answers[event.commandId] = null
        }
        val ticket = if (event.op == PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY) {
            synchronized(lock) { ++sharedSettingsReceived }
        } else {
            0L
        }
        // A presence result belongs to the request current when it arrived, in frame order with restatements.
        val stamp = when (event.op) {
            PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE -> PanelAssistantPresenceStore.requestStamp()
            PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE -> PanelAssistantLightsStore.requestStamp()
            else -> null
        }
        val stamped = if (stamp != null) {
            event.copy(args = JSONObject((event.args ?: JSONObject()).toString())
                .put(PanelAssistantStatedStore.STAMP, stamp))
        } else event
        scope.launch {
            val answer = try {
                run(stamped, receivedAt, ticket)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null)
            }
            synchronized(lock) {
                answers[event.commandId] = answer
                while (answers.size > maxRemembered) {
                    val oldest = answers.entries.firstOrNull { it.value != null } ?: break
                    answers.remove(oldest.key)
                }
            }
            enqueue(answer)
        }
    }

    /** A channel command the sidebar relays (it carries an `origin`). */
    fun onRelayed(event: PanelAssistantSessionEvent.Command) {
        val origin = event.origin ?: return
        relay(event.session, event.commandId, origin) {
            JSONObject().put("kind", "command").put("command_id", event.commandId).put("channel", event.channel.orEmpty())
                .apply { event.value?.let { put("value", it) } }
                .put("deadline_ms", event.deadlineMs ?: PanelAssistantTransportProtocol.DEFAULT_DEADLINE_MS)
        }
    }

    private fun relay(eventSession: String?, commandId: String, origin: PanelAssistantRelayOrigin, request: () -> JSONObject) {
        // A request for another session is a replay of an old one: nothing may run it.
        if (eventSession != session.token || closed) return
        val user = origin.user
        val connection = origin.connection
        // A malformed origin never runs, and never as Panel Assistant itself.
        if (user == null || connection == null) {
            return enqueue(Answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantTransportProtocol.CODE_INVALID_FORMAT, null))
        }
        val door = management.door()
            ?: return enqueue(Answer(commandId, PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null))
        val key = "$user\u0000$connection"
        var created = false
        val finished = mutableListOf<Relay>()
        val relay = synchronized(lock) {
            if (closed) return
            relays.getOrPut(key) {
                created = true
                // Every sidebar page and every log read brings a connection of its own, and nothing says when it is
                // over. One with nothing left to do ends here; its next request, if any, opens it again.
                relays.values.removeAll { it.idle && finished.add(it) }
                Relay(io.panelassistant.android.CommandOrigin.user(user).withConnection(connection), door)
            }
        }
        finished.forEach(Relay::close)
        // The connection belongs to this dispatcher generation, as a stub socket does: when a runtime replacement
        // stops it, the connection ends and its next request opens one on the live dispatcher.
        if (created) relay.stopped = door.onStopped {
            synchronized(lock) { if (relays[key] === relay) relays.remove(key) }
            relay.frames.close()
        }
        relay.handle(request())
    }

    /** One relay connection: the `/ui` frame handling, and the upload token each request in flight carries. */
    private inner class Relay(origin: io.panelassistant.android.CommandOrigin, door: io.panelassistant.android.ManageDoor) {
        private val carriers = java.util.concurrent.ConcurrentHashMap<String, PanelAssistantRelayBlobs>()
        val frames = io.panelassistant.android.http.UiFrames(
            door, origin, scope,
            sendObservation = { frame, after, live ->
                enqueue(Outgoing(after, live = live) { id -> PanelAssistantTransportProtocol.uiUpdate(id, session.token, frame) })
            },
        ) { frame, after -> leave(frame, after) }
        @Volatile var stopped: AutoCloseable? = null

        /** Without blobs no carrier shows a request in flight, so only the session's end closes it. */
        val idle: Boolean get() = management.blobs != null && carriers.isEmpty() && frames.idle

        fun close() {
            stopped?.close()
            frames.close()
        }

        fun handle(request: JSONObject) {
            val args = request.optJSONObject("args")
            // The upload token is the transfer's, never an argument of the operation.
            val token = args?.remove("blob_token")?.let(PanelAssistantBlobs::validToken)
            // A repeat of a command still in flight joins its run, so it keeps that run's carrier and the body it holds.
            val carrier = management.blobs?.let { blobs ->
                carriers.computeIfAbsent(request.optString("command_id")) { PanelAssistantRelayBlobs(blobs, token) }
            }
            frames.handle(request, carrier)
        }

        private fun leave(frame: JSONObject, after: () -> Unit) {
            val commandId = frame.getString("command_id")
            val interim = frame.optBoolean("interim")
            val carrier = if (interim) carriers[commandId] else carriers.remove(commandId)?.also { it.release() }
            val result = frame.opt("result")
            val text = when (result) {
                null -> null
                is String -> result
                else -> result.toString()
            }
            // A result over the frame limit moves as a blob through the request's own token (section 20.5).
            if (!interim && text != null && carrier?.canUpload == true && text.toByteArray(Charsets.UTF_8).size > INLINE_RESULT_BYTES) {
                scope.launch {
                    // No parameters: Panel Assistant serves only a bare media type, so a charset would turn the text into bytes.
                    val type = if (result is String) "text/plain" else "application/json"
                    val reference = runCatching { carrier.put(text.toByteArray(Charsets.UTF_8), type) }.getOrNull()
                    if (reference != null) {
                        frame.put("result", JSONObject().put("blob", reference))
                    } else {
                        frame.put("outcome", PanelAssistantTransportProtocol.OUTCOME_FAILED).put("code", PanelAssistantCommandProcessor.CODE_FAILED).remove("result")
                    }
                    answer(frame, after)
                }
                return
            }
            answer(frame, after)
        }

        private fun answer(frame: JSONObject, after: () -> Unit) = enqueue(Outgoing(after) { id ->
            val extra = JSONObject()
            for (key in listOf("status", "headers", "interim")) if (frame.has(key)) extra.put(key, frame.get(key))
            PanelAssistantTransportProtocol.commandResult(
                id, session.token, frame.getString("command_id"), frame.getString("outcome"),
                frame.opt("code") as? String, frame.opt("result"), extra.takeIf { it.length() > 0 },
            )
        })
    }

    private suspend fun run(event: PanelAssistantSessionEvent.Manage, receivedAt: Long, ticket: Long = 0L): Answer {
        fun refused(code: String) = Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, code, null)
        val deadline = event.deadlineMs ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        if (monotonicMillis() - receivedAt > deadline) return refused(PanelAssistantCommandProcessor.CODE_EXPIRED)
        if (event.op == PanelAssistantEntityFilterManagement.APPLY || event.op == PanelAssistantEntityFilterManagement.RELEASE) {
            if (event.argsMalformed) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            if (PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT !in session.capabilities ||
                PanelAssistantEntityFilterManagement.CAPABILITY !in session.capabilities) {
                return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            }
            val handler = management.entityFilters ?: return refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND)
            val reply = handler.request(event.op, event.args ?: JSONObject(), entityFilterBinding) {
                !closed && monotonicMillis() - receivedAt <= deadline
            } ?: return refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND)
            return Answer(
                event.commandId, reply.outcome, reply.code, reply.result,
                entityFilterApplied = reply.outcome == PanelAssistantTransportProtocol.OUTCOME_APPLIED,
            )
        }
        if (event.op == PanelLocalAccountManagement.PROBE || event.op == PanelLocalAccountManagement.OFFER) {
            if (event.argsMalformed) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val handler = management.localAccount ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            val activeRoute = route ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            val accepted = handler.request(event.op, event.args, session, activeRoute) {
                !closed && isSessionCurrent() && monotonicMillis() - receivedAt <= deadline
            }
            return if (accepted) Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, null)
            else refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
        }
        if (event.op.startsWith("adb.")) {
            if (event.argsMalformed) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            if (PanelAssistantTransportProtocol.CAPABILITY_LOCAL_ADB !in session.capabilities) return refused("not_commandable")
            if (event.op == "adb.cmd" && PanelAssistantTransportProtocol.CAPABILITY_LOCAL_ADB_COMMANDS !in session.capabilities) return refused("not_commandable")
            val channel = management.localAdb ?: return refused("not_commandable")
            val reply = channel.request(event.op, event.args ?: JSONObject()) {
                !closed && monotonicMillis() - receivedAt <= deadline
            }
            return Answer(event.commandId, reply.outcome, reply.code, reply.result)
        }
        if (event.op in PanelBleWire.GATT_OPERATIONS) {
            if (event.argsMalformed) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            val connections = bluetoothConnections ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            // A device that refuses or leaves is an ordinary answer, with its own `error`.
            val result = connections.request(event.op, event.args ?: JSONObject())
                ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            return Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, result)
        }
        if (event.op == "profiles.managed_apply" || event.op == "profiles.managed_status") {
            val reply = management.managedProfileRequest(event.op, event.args ?: JSONObject()) {
                !closed && monotonicMillis() - receivedAt <= deadline
            } ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
            return Answer(event.commandId, reply.outcome, reply.code, reply.result)
        }
        return when (event.op) {
            PanelAssistantTransportProtocol.MANAGE_SNAPSHOT -> {
                val snapshot = management.snapshot()
                Answer(
                    event.commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, null,
                    JSONObject().put("health", snapshot.health).put("status", snapshot.status),
                )
            }
            PanelAssistantTransportProtocol.MANAGE_SETTINGS -> {
                val settings = event.settings ?: return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
                val admit = { !closed && monotonicMillis() - receivedAt <= deadline }
                when (val code = management.applySettings(settings, admit)) {
                    null -> Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, null)
                    PanelAssistantCommandProcessor.CODE_FAILED ->
                        Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_FAILED, code, null)
                    else -> refused(code)
                }
            }
            // Facts belong to the session that states them: a push from an ended or replaced session stores nothing.
            PanelAssistantTransportProtocol.MANAGE_HA_AREA_REFRESH, PanelAssistantTransportProtocol.MANAGE_HA_FACTS_UPDATE,
            PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE, PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE -> {
                val admit = { !closed && monotonicMillis() - receivedAt <= deadline }
                val stored = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    management.storeHaFacts(event.op, event.args ?: JSONObject(), session.token, admit)
                }
                if (stored.isNotEmpty()) Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, null)
                else Answer(event.commandId, PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null)
            }
            PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY -> {
                val store = sharedSettings ?: return refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND)
                val logsGranted = logs != null && PanelAssistantTransportProtocol.CAPABILITY_LOGS in session.capabilities
                val reply = synchronized(store) {
                    if (ticket < sharedSettingsRan) {
                        PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_SUPERSEDED, null, null)
                    } else {
                        sharedSettingsRan = ticket
                        // Checked inside the record's commit, under the lock an account cutover also takes. The cutover runs in
                        // this session, so its clear moves the route before the session is replaced; a reconnect moves the session.
                        PanelAssistantSharedSettings.apply(
                            event.args ?: JSONObject(), store, logsGranted,
                            admit = { !closed && isSessionCurrent() }, route = route,
                        ) { sources ->
                            !closed && logs?.regrant(logLease, sources) == true
                        }
                    }
                }
                // After the record, outside the store's lock: the panel moves to the All panels values on its own scope.
                if (reply.outcome == PanelAssistantTransportProtocol.OUTCOME_APPLIED) management.rendererFleetChanged()
                Answer(event.commandId, reply.outcome, reply.code, reply.result)
            }
            "backup_reclaim_inventory", "backup_reclaim_read", "backup_reclaim_preview", "backup_reclaim_commit" -> {
                if (PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT !in session.capabilities) {
                    return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
                }
                if (event.argsMalformed) return refused(PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
                val authenticated = reclaimSession ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
                val reply = management.reclaimRequest(event.op, event.args ?: JSONObject(), authenticated) { action ->
                    reclaimOwner.run {
                        when {
                            closed -> "session_closed"
                            monotonicMillis() - receivedAt > deadline -> PanelAssistantCommandProcessor.CODE_EXPIRED
                            else -> action()
                        }
                    }
                } ?: return refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
                Answer(event.commandId, reply.outcome, reply.code, reply.result)
            }
            else -> {
                val reply = management.request(event.op, event.args ?: JSONObject())
                    ?: return refused(PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND)
                Answer(event.commandId, reply.outcome, reply.code, reply.result)
            }
        }
    }

    /** End the session's requests; one still running is cancelled and never answered. */
    fun close() {
        val ending = io.panelassistant.android.control.RemoteDebugSecurityTransitionGate.withLock {
            synchronized(lock) {
                closed = true
                entityFilterAppliedMessageId = null
                relays.values.toList().also { relays.clear() }
            }
        }
        // Every relayed connection ends with the session: its subscriptions stop and its commands fail.
        ending.forEach(Relay::close)
        bluetoothConnections?.close()
        job.cancel()
    }

    /** The next message to send as message [id], or null. */
    fun next(id: Long): String? {
        while (true) {
            val outgoing = synchronized(lock) {
                if (closed) return null
                val next = outbox.removeFirstOrNull() ?: return null
                entityFilterAppliedMessageId = id.takeIf { next.entityFilterApplied }
                next
            }
            // An update whose subscription ended while it queued never leaves; its slot still frees.
            if (outgoing.live?.invoke() == false) {
                outgoing.after()
                continue
            }
            return outgoing.build(id).also { outgoing.after() }
        }
    }

    /** Called by the sole sender only after the exact frame's send has returned successfully. */
    fun onSent(id: Long) {
        val refresh = synchronized(lock) {
            if (closed || entityFilterAppliedMessageId != id) return
            entityFilterAppliedMessageId = null
            onEntityFilterApplied
        }
        try {
            refresh()
        } catch (_: Exception) {
            // A diagnostic status refresh cannot fail an already-sent management reply.
        }
    }

    private companion object {
        /** Section 20.5: a relayed result larger than this moves as a blob. */
        const val INLINE_RESULT_BYTES = 256 * 1024
    }
}
