package io.panelassistant.android.http

import io.ktor.http.ContentType
import io.panelassistant.android.CommandOrigin
import io.panelassistant.android.ManageBlobs
import io.panelassistant.android.ManageDoor
import io.panelassistant.android.ManageReply
import io.panelassistant.android.ManageSink
import io.panelassistant.android.ManageSubscription
import io.panelassistant.android.RestApiEpoch
import io.panelassistant.android.panelassistant.CommandValue
import io.panelassistant.android.panelassistant.PanelAssistantChannelCatalog
import io.panelassistant.android.panelassistant.PanelAssistantCommand
import io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.panelassistant.android.security.ApprovalBroker
import io.panelassistant.android.security.LocalApprovalBroker
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * One connection's request objects (protocol section 20.2), whichever door carries them: the stub's `/ui` socket
 * and the sidebar relay over Panel Assistant's session each make one per connection and hand it every request.
 * Every request enters [dispatcher] with [origin]; answers, interim `pending_approval` answers (marked `interim`)
 * and subscription updates leave through [send] as one frame each. A `pending_approval` without `interim` is
 * final, as an HTTP 202 approval answer is. [close] ends every subscription the connection holds.
 *
 * [uploads] answers `blob.upload` itself (the stub's own blob slots); without it that name reaches the dispatcher,
 * which serves no such name, as the relay requires (Panel Assistant answers it before the panel sees it).
 */
internal class UiFrames(
    private val dispatcher: ManageDoor,
    private val origin: CommandOrigin,
    private val scope: CoroutineScope,
    private val uploads: StubBlobs? = null,
    private val admits: (kind: String, operation: String, args: JSONObject) -> Boolean = { _, _, _ -> true },
    private val admitsWithoutRest: (kind: String, operation: String, args: JSONObject) -> Boolean = { _, _, _ -> true },
    private val restEpoch: () -> RestApiEpoch? = { null },
    private val serializeAdmission: (() -> Unit) -> Unit = { it() },
    private val sendGuarded: ((frame: JSONObject, after: () -> Unit, admits: () -> Boolean, revoked: JSONObject?) -> Unit)? = null,
    private val send: (frame: JSONObject, after: () -> Unit) -> Unit,
) {
    private class Subscription(val handle: ManageSubscription, val args: JSONObject, val epoch: RestApiEpoch?)

    private val subscriptions = ConcurrentHashMap<String, Subscription>()
    private val scopedApprovals = ConcurrentHashMap.newKeySet<String>()
    private val open = AtomicBoolean(true)
    private fun admitsAt(epoch: RestApiEpoch?, kind: String, op: String, args: JSONObject): Boolean =
        admits(kind, op, args) && (restEpoch() === epoch || admitsWithoutRest(kind, op, args))

    private fun send(frame: JSONObject) = send(frame) {}

    private fun replyFrame(commandId: String, reply: ManageReply) =
        JSONObject().put("command_id", commandId).put("outcome", reply.outcome)
            .apply { reply.code?.let { put("code", it) } }
            // The route's own status, when it did not succeed, as the HTTP transport reports it.
            .apply { if (reply.status !in 200..299) put("status", reply.status) }
            .apply { if (reply.result != null) put("result", reply.result) }
            .apply { replyHeaders(reply)?.let { put("headers", it) } }

    private fun answer(commandId: String, reply: ManageReply) = send(replyFrame(commandId, reply))

    private fun answerNamed(commandId: String, reply: ManageReply, authorized: (() -> Boolean)?) {
        if (authorized == null || sendGuarded == null) return answer(commandId, reply)
        // An aborted URL transfer has an existing cancellation response with no request data.
        val refusal = if (reply.status == 499 && reply.result is JSONObject &&
            reply.result.optString("error") == "cancelled"
        ) {
            replyFrame(commandId, ManageReply(reply.outcome, reply.code, JSONObject().put("error", "cancelled"), status = 499))
        } else replyFrame(commandId, RestApiGate.refusedReply())
        sendGuarded.invoke(replyFrame(commandId, reply), {}, authorized, refusal)
    }

    private fun answer(commandId: String, outcome: String, code: String? = null, result: Any? = null) =
        answer(commandId, ManageReply(outcome, code, result))

    private fun interim(commandId: String, approvalId: String) = send(
        JSONObject().put("command_id", commandId).put("outcome", PanelAssistantTransportProtocol.OUTCOME_PENDING_APPROVAL)
            .put("interim", true).put("result", JSONObject().put("approval_id", approvalId)),
    )

    /** Handle one request object; [request] is null when the frame was not one. [blobs] carry its bodies. */
    @Synchronized fun handle(request: JSONObject?, blobs: ManageBlobs?) {
        if (!open.get()) return
        val commandId = request?.optString("command_id").orEmpty()
        if (request == null || commandId.isEmpty()) {
            return answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantTransportProtocol.CODE_INVALID_FORMAT)
        }
        val epoch = restEpoch()
        val kind = request.optString("kind")
        val op = request.optString("op")
        val args = request.optJSONObject("args") ?: JSONObject()
        if (!admitsAt(epoch, kind, op, args)) return answer(commandId, RestApiGate.refusedReply())
        when (kind) {
            "command" -> command(commandId, request) { admitsAt(epoch, kind, op, args) }
            "manage" -> when (op) {
                "subscribe" -> subscribe(commandId, args, epoch)
                "unsubscribe" -> {
                    subscriptions.remove(args.optString("subscription"))?.handle?.close()
                    answer(commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED)
                }
                else -> {
                    val requiresRest = !admitsWithoutRest(kind, op, args)
                    val restAdmission = {
                        admits(kind, op, args) && restEpoch() === epoch
                    }
                    val requestOrigin = if (requiresRest) origin.withExecutionAdmission(
                        { open.get() && restAdmission() },
                        admitRest = restAdmission,
                        restReplyEpoch = requireNotNull(epoch),
                        serialize = serializeAdmission,
                    ) else origin
                    val authorized = requestOrigin.admitsExecution.takeIf { requiresRest }
                    val done: (ManageReply) -> Unit = { reply -> answerNamed(commandId, reply, authorized) }
                    if (op == "blob.upload" && uploads != null) {
                        upload(requestOrigin, uploads, args, done)
                    } else {
                        dispatcher.manage(commandId, op, args, requestOrigin, blobs, done)
                    }
                }
            }
            else -> answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantTransportProtocol.CODE_INVALID_FORMAT)
        }
    }

    private fun admitsObservation(id: String, subscription: Subscription): Boolean =
        open.get() && subscriptions[id] === subscription &&
            admitsAt(subscription.epoch, "manage", "subscribe", subscription.args)

    /** Stop subscriptions revoked by a change to the direct peer's authorization. */
    @Synchronized fun recheckSubscriptions() {
        subscriptions.forEach { (id, subscription) ->
            if (!admitsObservation(id, subscription) && subscriptions.remove(id, subscription)) {
                subscription.handle.close()
            }
        }
    }

    /** End the connection: its commands still waiting fail, and every subscription it holds ends. */
    @Synchronized fun close() {
        open.set(false)
        subscriptions.clear()
        scopedApprovals.forEach(::releaseApproval)
        dispatcher.closeOrigin(origin)
    }

    private fun releaseApproval(id: String) {
        if (scopedApprovals.remove(id)) LocalApprovalBroker.instance.deny(id)
    }

    private fun command(commandId: String, request: JSONObject, authorized: () -> Boolean) {
        val deadlineMs = request.optLong("deadline_ms", DEFAULT_DEADLINE_MS)
        val value = request.opt("value")
        val channel = request.optString("channel")
        // The value decodes as Panel Assistant's does. A channel that takes no commands keeps its raw value, so the
        // dispatcher answers it as the unknown channel it is.
        val descriptor = PanelAssistantChannelCatalog.describe(channel)
            ?.takeIf { it.platform in PanelAssistantCommandProcessor.COMMANDABLE_PLATFORMS }
        val decoded = if (descriptor == null) CommandValue.Text(value?.toString().orEmpty())
        else io.panelassistant.android.panelassistant.decode(descriptor, value)
        if (decoded == null) {
            answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            return
        }
        // A command held for panel approval can run again only under the same door authority.
        val commandOrigin = if (origin.peerAddress != null && !origin.isLoopback) {
            val approvalScope = if (channel == "camera_enabled") UUID.randomUUID().toString() else null
            origin.withExecutionAdmission({ open.get() && authorized() }, approvalScope)
        } else origin
        val broker = LocalApprovalBroker.instance
        fun run(heldApproval: String?) {
            val deadlineAt = System.nanoTime() / 1_000_000 + deadlineMs
            dispatcher.submit(
                PanelAssistantCommand(
                    channel = channel,
                    value = decoded,
                    requestId = commandId,
                    admit = {
                        when {
                            !open.get() -> PanelAssistantCommandResult.Failed(PanelAssistantCommandProcessor.CODE_FAILED)
                            !authorized() ->
                                PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE)
                            System.nanoTime() / 1_000_000 > deadlineAt ->
                                PanelAssistantCommandResult.Refused(PanelAssistantCommandProcessor.CODE_EXPIRED)
                            else -> null
                        }
                    },
                ),
                commandOrigin,
            ) { result ->
                if (heldApproval != null) releaseApproval(heldApproval)
                val awaitingOrRefused = result is PanelAssistantCommandResult.ApprovalPending ||
                    result is PanelAssistantCommandResult.Refused && result.code == PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE
                if (awaitingOrRefused && !authorized()) {
                    if (result is PanelAssistantCommandResult.ApprovalPending) broker.deny(result.approvalId)
                    return@submit answer(commandId, RestApiGate.refusedReply())
                }
                if (result !is PanelAssistantCommandResult.ApprovalPending) return@submit answer(commandId, commandReply(result))
                // One interim answer per command, even when replay could not consume the approval.
                if (heldApproval != null) {
                    if (commandOrigin.approvalScope != null) broker.deny(result.approvalId)
                    return@submit answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_APPROVAL_TIMEOUT)
                }
                if (commandOrigin.approvalScope != null) {
                    scopedApprovals.add(result.approvalId)
                    // The command worker may report the prompt after the socket has closed.
                    if (!open.get()) return@submit releaseApproval(result.approvalId)
                }
                interim(commandId, result.approvalId)
                scope.launch {
                    val heldAt = System.nanoTime()
                    try {
                        while (true) {
                            delay(APPROVAL_POLL_MS)
                            if (!authorized()) {
                                broker.deny(result.approvalId)
                                releaseApproval(result.approvalId)
                                answer(commandId, RestApiGate.refusedReply())
                                break
                            }
                            when (broker.state(result.approvalId)) {
                                ApprovalBroker.State.PENDING -> continue
                                ApprovalBroker.State.APPROVED -> { run(heldApproval = result.approvalId); break }
                                ApprovalBroker.State.ABSENT -> {
                                    releaseApproval(result.approvalId)
                                    val expired = (System.nanoTime() - heldAt) / 1_000_000 >= ApprovalBroker.DEFAULT_TTL_MS
                                    answer(
                                        commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED,
                                        if (expired) PanelAssistantCommandProcessor.CODE_APPROVAL_TIMEOUT else PanelAssistantCommandProcessor.CODE_APPROVAL_DENIED,
                                    )
                                    break
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        releaseApproval(result.approvalId)
                        throw cancelled
                    }
                }
            }
        }
        run(heldApproval = null)
    }

    private fun subscribe(commandId: String, args: JSONObject, epoch: RestApiEpoch?) {
        // A fresh request must not attach to a family worker whose earlier REST grant was revoked.
        recheckSubscriptions()
        // The wire subscription ID is the command ID. Each live ID must name exactly one handle.
        if (subscriptions.containsKey(commandId)) {
            return answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
        }
        val family = args.optString("family")
        // Updates queue behind the `applied` answer that names their subscription.
        val answered = CompletableDeferred<Subscription?>()
        // Every other argument reaches each read of the family (a visible wizard's presence).
        val familyArgs = JSONObject(args.toString()).apply { remove("family") }
        val subscriptionOrigin = if (admitsWithoutRest("manage", "subscribe", args)) origin
        else origin.withExecutionAdmission(
            { open.get() && admitsAt(epoch, "manage", "subscribe", args) },
            serialize = serializeAdmission,
        )
        val subscription = dispatcher.subscribe(family, subscriptionOrigin, sink = ManageSink { value, known, delivered ->
            val update = JSONObject().put("subscription", commandId).put(
                "observations",
                JSONArray().put(
                    JSONObject().put("channel", family).put("state", if (known) "known" else "unavailable")
                        .put("value", if (known) value ?: JSONObject.NULL else JSONObject.NULL),
                ),
            )
            scope.launch {
                val active = answered.await()
                // The outflow queue rechecks this handle even if the client has since reused its wire ID.
                val authorized = { active != null && admitsObservation(commandId, active) }
                when {
                    !authorized() -> delivered()
                    sendGuarded != null -> sendGuarded.invoke(update, delivered, authorized, null)
                    else -> send(update, delivered)
                }
            }
        }, args = familyArgs)
        if (subscription == null) {
            answer(commandId, PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_INVALID_VALUE)
            answered.complete(null)
        } else {
            val active = Subscription(subscription, args, epoch)
            subscriptions[commandId] = active
            answer(commandId, PanelAssistantTransportProtocol.OUTCOME_APPLIED, result = JSONObject().put("subscription", commandId))
            answered.complete(active)
        }
    }

    /** Section 20.5: the stub answers this itself, without reaching the panel's operations. */
    private fun upload(origin: CommandOrigin, slots: StubBlobs, args: JSONObject, done: (ManageReply) -> Unit) {
        val reply = origin.runIfAdmitted {
            val minted = slots.mintUpload(
                args.optString("type").ifEmpty { ContentType.Application.OctetStream.toString() },
                args.optLong("size", -1).takeIf { it >= 0 },
            )
            if (minted == null) ManageReply(
                PanelAssistantTransportProtocol.OUTCOME_REFUSED, PanelAssistantCommandProcessor.CODE_INVALID_VALUE,
                JSONObject().put("error", "too-large").put("max_size", StubBlobs.MAX_BYTES),
            ) else ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, code = null, result = minted)
        }
        done(reply ?: RestApiGate.refusedReply())
    }

    private companion object {
        const val APPROVAL_POLL_MS = 1_000L
        const val DEFAULT_DEADLINE_MS = 10_000L
    }
}

/**
 * The `x-*` headers a route set (screenshot id, input route, profile presentation) and a download's
 * `content-disposition` (its file name), lower-cased as the page transport reads them over HTTP; null when there
 * are none.
 */
private fun replyHeaders(reply: ManageReply): JSONObject? {
    val named = reply.headers.filter { (name, _) ->
        val lower = name.lowercase()
        (lower.startsWith("x-") && lower != "x-frame-options" && lower != "x-content-type-options") || lower == "content-disposition"
    }
    if (named.isEmpty()) return null
    return JSONObject().apply { named.forEach { (name, value) -> put(name.lowercase(), value) } }
}

private fun commandReply(result: PanelAssistantCommandResult): ManageReply = when (result) {
    PanelAssistantCommandResult.Applied -> ManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null)
    PanelAssistantCommandResult.Superseded -> ManageReply(PanelAssistantTransportProtocol.OUTCOME_SUPERSEDED, null)
    is PanelAssistantCommandResult.ApprovalPending -> ManageReply(
        PanelAssistantTransportProtocol.OUTCOME_PENDING_APPROVAL, null, JSONObject().put("approval_id", result.approvalId),
    )
    is PanelAssistantCommandResult.Refused -> ManageReply(PanelAssistantTransportProtocol.OUTCOME_REFUSED, result.code)
    is PanelAssistantCommandResult.Failed -> ManageReply(PanelAssistantTransportProtocol.OUTCOME_FAILED, result.code)
}
