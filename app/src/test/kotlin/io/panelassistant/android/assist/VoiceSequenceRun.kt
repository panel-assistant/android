package io.panelassistant.android.assist

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import io.panelassistant.android.audio.MicPurpose
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PageCaptureSession
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.camera.TalkBack
import io.panelassistant.android.control.Broken
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStream
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException

/** [steps], and whether the Broadcast card still takes no press while it finishes the last broadcast. */
internal data class VoiceCase(val steps: List<VoiceStep>, val cardWaits: Boolean = true)

/** The step after which a rule was broken, and the rule. */
internal data class VoiceFailure(val index: Int, val broken: Broken)

/**
 * Plays one [VoiceCase] against the panel's real voice assistant, Broadcast button and calls, and has
 * [VoiceOwnerView] watch. Home Assistant, Panel Assistant's card, the other panel, the page that records, the speaker
 * and the microphone hardware are played here, on one clock, with a frame of sound every 10 ms that says when it was made.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class VoiceSequenceRun(private val case: VoiceCase, private val trace: ((String) -> Unit)? = null) : VoicePanelRig() {
    private val view = VoiceOwnerView { nowMs() }
    val reached: Set<String> get() = view.reached
    val pressesHeard get() = view.pressesHeard

    override fun nowNs() = nowMs() * 1_000_000L
    private fun nowMs() = STARTS_AT_MS + clock.currentTime
    private fun note(what: String) { trace?.invoke("%8.2f  %s".format((nowMs() - STARTS_AT_MS) / 1_000.0, what)) }

    /** Runs [work] in [ms] of the clock's time. */
    private fun later(ms: Long, work: () -> Unit): Job = scope.launch { delay(ms); work() }

    fun run(): VoiceFailure? {
        SystemClock.beginSensorTest()
        VoiceAttention.microphoneOn = false
        try {
            build()
            VoiceAttention.haloChanged = {}
            state.setChangeListener { streamId ->
                conversation.state(state.current())
                VoiceAttention.phase(state.current(), streamId != null && stream.isBroadcast(streamId))
            }
            connect()
            coordinator.start()
            pass(2_000)
            for ((index, step) in case.steps.withIndex()) {
                note(step.toString())
                play(step)
                // What a step starts at once is seen before the next.
                pass(TICK_MS)
                broken()?.let { return VoiceFailure(index, it) }
            }
            return null
        } finally {
            job.cancel()
            VoiceAttention.haloChanged = null
            VoiceAttention.stopRinging()
            VoiceAttention.broadcast(false, null)
            VoiceAttention.phase(VoiceState.OFF)
            VoiceAttention.microphoneOn = false
            SystemClock.endSensorTest()
        }
    }

    private fun broken() = failure?.let { Broken("nothing crashes", it.stackTraceToString().lineSequence().take(6).joinToString(" | ")) } ?: view.broken

    // --- Time, and the room's sound.

    private var ticks = 0
    private fun pass(ms: Long) {
        repeat((ms / TICK_MS).toInt()) {
            if (!ownerMute) mic.pushFrame(roomSound(), nowNs())
            clock.advanceTimeBy(TICK_MS)
            clock.runCurrent()
            SystemClock.advanceSensorTest(TICK_MS)
            notice()
            if (connected) homeAssistantReads()
            clock.runCurrent()
            if (++ticks % 25 == 0) pageTicks()
            if (ticks % 5 == 0) view.look(seen())
            if (broken() != null) return
        }
    }

    /** 10 ms of the room, which says when it was heard. */
    private fun roomSound() = ShortArray(MicrophoneSource.SAMPLES_PER_FRAME).also {
        val tick = (nowMs() / TICK_MS).toInt()
        it[0] = (tick and 0x7fff).toShort()
        it[1] = (tick shr 15).toShort()
    }
    private fun madeAt(first: Int, second: Int) = ((second.toLong() shl 15) or first.toLong()) * TICK_MS

    private val seenListening = mutableSetOf<Any>()

    /** The panel has begun to listen since the last look. */
    private fun notice() {
        for (lease in mic.leases) if (lease.purpose == MicPurpose.ASSIST && seenListening.add(lease)) {
            note("the panel listens")
            view.listens()
        }
    }

    private fun seen(): VoiceSeen {
        val open = mic.activeLeases
        val card = conversation.card
        return VoiceSeen(
            atMs = nowMs(),
            hearsCommand = open.any { it.purpose == MicPurpose.ASSIST },
            halo = VoiceAttention.halo,
            lit = lit,
            card = card != null,
            cardLive = card?.live == true,
            thinkingSound = thinking,
            wakeWord = coordinator.listening && !coordinator.running && !playing.gatesWake && open.any { it.purpose == MicPurpose.WAKE_WORD },
            microphoneHeld = mic.leases.any { !it.closed },
            androidMark = foregroundHeld,
            othersHear = open.any { it.purpose == MicPurpose.INTERCOM },
            microphoneNotice = VoiceAttention.microphoneOn,
            speakNow = talkCard == TalkCard.LIVE,
            callOpen = hidden?.closed == false || socket?.closed == false || otherSpeaks,
        )
    }

    // --- Home Assistant.

    private var connected = false
    private var nextId = 2L
    private var handlers = 0
    private var ids = 0
    private var answering = Answering.PLAIN
    private var taking = Taking.AT_ONCE
    /** What Home Assistant still means to say, by the request it answers; a lost connection ends it all. */
    private val scripts = mutableMapOf<Long, Job>()
    /** Whose sound arrives under each handler. */
    private val turns = mutableMapOf<Int, Long>()
    private val presses = mutableMapOf<Int, VoiceOwnerView.Press>()
    private val pressRequests = ArrayDeque<VoiceOwnerView.Press>()

    private fun connect() {
        if (connected) return
        connected = true
        nextId = 2L
        openSession(broadcastRoom = "entry-1")
        view.connected(true)
    }

    private fun disconnect() {
        if (!connected) return
        connected = false
        note("the connection is lost")
        scripts.values.forEach { it.cancel() }
        scripts.clear()
        pressRequests.clear()
        announcing = null
        ringing = false
        view.connected(false)
        closeSession()
        socket?.inbound?.close()
        if (talkCard != TalkCard.IDLE) talkCard = TalkCard.IDLE
    }

    private fun script(id: Long, says: suspend () -> Unit) {
        scripts[id] = scope.launch { says() }
    }

    private fun homeAssistantReads() {
        while (true) {
            val id = nextId
            val request = JSONObject(voice.next(id) ?: stream.next(id) ?: return)
            nextId++
            when (request.getString("type")) {
                PanelAssistantVoice.COMMAND_VOICE_RUN -> turn(id, request.getBoolean("continued"))
                PanelAssistantVoice.COMMAND_BROADCAST_AUDIO -> broadcastAsked(id)
                PanelAssistantVoice.COMMAND_VOICE_PLAYED -> { played(request); result(id) }
                "unsubscribe_events" -> {
                    val ended = request.getLong("subscription")
                    note("the panel gives up request $ended")
                    scripts.remove(ended)?.cancel()
                    view.withdrawn(ended)
                    result(id)
                }
                else -> result(id)
            }
        }
    }

    private fun result(id: Long, handler: Int? = null, success: Boolean = true) {
        val answer = JSONObject().put("id", id).put("type", "result").put("success", success)
        if (handler != null) answer.put("result", JSONObject().put("handler_id", handler))
        voice.onFrame(answer, HELLO) || stream.onFrame(answer, HELLO)
    }

    private fun say(id: Long, kind: String, vararg fields: Pair<String, Any>) {
        val said = event(id, kind, *fields)
        voice.onFrame(said, HELLO) || stream.onFrame(said, HELLO)
    }

    private fun turn(id: Long, continued: Boolean) {
        view.asked(id)
        val how = if (continued && answering == Answering.ASKS) Answering.PLAIN else answering
        note("Home Assistant hears turn $id: $how")
        val handler = ++handlers
        script(id) {
            when (how) {
                Answering.NEVER_STARTS -> return@script
                Answering.STARTS_LATE -> delay(6_000)
                else -> delay(50)
            }
            if (how == Answering.REFUSES) { view.turnOver(id); return@script result(id, success = false) }
            turns[handler] = id
            view.started(id)
            result(id, handler)
            delay(if (how == Answering.AT_ONCE) 200 else if (how == Answering.NO_SPEECH) 5_000 else 1_500)
            if (how == Answering.NEVER_HEARS) return@script
            view.commandHeard(id)
            say(id, "listen_end")
            if (how == Answering.NEVER_REPLIES) return@script
            if (how == Answering.NO_SPEECH) {
                view.turnOver(id)
                say(id, "error", "code" to "stt-no-text-recognized")
                return@script say(id, "end", "outcome" to "error")
            }
            if (how != Answering.AT_ONCE) delay(200)
            say(id, "transcript", "text" to "turn on the light")
            if (how == Answering.SLOW) delay(20_000) else if (how != Answering.AT_ONCE) delay(500)
            say(id, "reply", "text" to "Done", "final" to true)
            val name = "r${ids++}"
            val asks = how == Answering.ASKS
            val plays = how != Answering.NO_SOUND
            view.asked(name, VoiceOwnerView.Says.REPLY, asks, plays, turn = id)
            say(id, "play", "url" to if (plays) "/$name" else "/$name/broken", "continue_conversation" to asks)
            view.turnOver(id)
            say(id, "end", "outcome" to "action_done")
        }
    }

    override fun sent(frame: ByteArray) {
        if (frame.size == 1) return
        val made = madeAt((frame[1].toInt() and 0xff) or (frame[2].toInt() shl 8), (frame[3].toInt() and 0xff) or (frame[4].toInt() shl 8))
        val handler = frame[0].toInt() and 0xff
        presses[handler]?.let { return view.heard(Listener.ROOMS, made, from = it) }
        view.heard(Listener.HOME_ASSISTANT, made, turn = checkNotNull(turns[handler]) { "sound for handler $handler, which nobody named" })
    }

    // --- What Home Assistant has the panel say.

    /** The announcement Home Assistant waits to hear about; it makes no other meanwhile. */
    private var announcing: String? = null
    private var ringing = false

    private fun announce(name: String, url: String, asks: Boolean, what: VoiceOwnerView.Says) {
        // Home Assistant ends its own turn first.
        scripts.values.forEach { it.cancel() }
        announcing = name
        view.asked(name, what, asks)
        say(HELLO, "voice_announce", "announce_id" to name, "url" to url, "listen_after" to asks)
    }

    private fun ring() {
        if (!ringing || !connected) return
        // In a call it waits, and goes on once the call is over.
        if (call?.talks == true || announcing != null) { later(2_000, ::ring); return }
        val name = "t${ids++}"
        announce(name, "/$name/timer_finished.flac", asks = false, VoiceOwnerView.Says.RING)
    }

    private fun played(request: JSONObject) {
        val name = request.optString("announce_id").ifEmpty { return }
        val stopped = request.optString("outcome") == PanelAssistantVoice.OUTCOME_STOPPED
        note("$name was ${if (stopped) "stopped" else "played"}")
        view.receipt(name, stopped)
        if (announcing == name) announcing = null
        if (name[0] == 't') if (stopped) ringing = false else later(2_000, ::ring)
    }

    // --- The speaker.

    override fun sound(url: String?): AudioPlaybackRun = object : AudioPlaybackRun {
        private val name = url?.removePrefix("https://ha.example/")?.substringBefore('/') ?: "chime"
        override suspend fun execute() {
            if (url?.endsWith("/broken") == true) throw IOException("cannot play")
            starts(name)
            var whole = false
            try {
                delay(if (url == null) 600L else SOUND_MS)
                whole = true
            } finally {
                // A player that is cut off takes a moment to let go.
                if (!whole) withContext(NonCancellable) { delay(100) }
                ends(name, whole)
            }
        }
        override fun cancel() = Unit
    }

    private fun starts(name: String) { note("$name sounds"); view.soundStarts(name) }
    private fun ends(name: String, whole: Boolean) { note("$name ${if (whole) "ends" else "is cut off"}"); view.soundEnds(name, whole) }

    override val stream by lazy { PanelAssistantVoiceStream(player, requireAcceptance = true, onBroadcast = VoiceAttention::broadcast) }

    override val player = object : PanelAssistantVoiceStreamPeer {
        override fun clientId() = "C".repeat(43)
        override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) = Unit
        override fun receive(frame: ByteArray, text: Boolean) = Unit
        override fun mute() = Unit
        override fun unmute() = Unit
        override fun close() = Unit
        override fun permitOutput(streamId: String, broadcast: Boolean): () -> Unit {
            var whole = false
            starts(streamId)
            val end = later(SOUND_MS) {
                whole = true
                if (connected) say(HELLO, PanelAssistantVoiceStream.EVENT_STREAM_END, "stream_id" to streamId, "outcome" to "played")
            }
            return { end.cancel(); ends(streamId, whole) }
        }
    }

    // --- The dashboard: the finger, the page that records, and the Broadcast card.

    private var lit = true
    private var finger = false
    private var pageRecording = false
    private var pageBeganAt = 0L
    private val pageCapture = PageCaptureSession(
        listening = { coordinator }, yieldable = { true }, idle = { mic.activeLeases.isEmpty() }, recording = { pageRecording }, nowMs = ::nowMs,
    )
    private val broadcast = PanelBroadcast(scope, voice, pressed("broadcast"), appTapping = { false })

    // As the service has it.
    private fun pressed(claim: String) = PressedMicrophone(
        muted = { ownerMute }, usable = { true }, source = { mic }, foreground = { claims.set(claim, it) },
        pauseListening = { coordinator.yieldToBroadcast() }, resumeListening = { coordinator.resumeAfterPage() },
    )

    private fun touched(action: Int, atMs: Long = nowMs()) {
        broadcast.touched(action, atMs)
        link.touched(action)
    }

    /** A tap elsewhere on the dashboard; on a dark screen it only wakes it. */
    private fun tap(does: () -> Unit) {
        if (!lit) return play(VoiceStep.Lit(true))
        if (finger) {
            lands()
            touched(MotionEvent.ACTION_POINTER_DOWN)
            view.fingerUp()
            touched(MotionEvent.ACTION_POINTER_UP)
        } else {
            touched(MotionEvent.ACTION_DOWN)
            touched(MotionEvent.ACTION_UP)
        }
        // The page's click comes after the finger.
        pass(TICK_MS)
        does()
    }

    private enum class TalkCard { IDLE, STARTING, LIVE, FINISHING }
    private var talkCard = TalkCard.IDLE
        set(value) { if (field != value) note("the Broadcast card: $value"); field = value }

    /** A touch that the dashboard has yet to hear of. */
    private var landing: (() -> Unit)? = null
    private fun lands() { landing?.also { landing = null }?.invoke() }

    private fun holdTalk(lateMs: Long) {
        if (!lit) return play(VoiceStep.Lit(true))
        if (finger) return talkAgain()
        finger = true
        val free = connected && call == null && (talkCard == TalkCard.IDLE || !case.cardWaits && talkCard == TalkCard.FINISHING)
        val press = view.fingerDown(free)
        val landedMs = nowMs()
        landing = { pressTalk(press, free, landedMs) }
        if (lateMs == 0L) lands() else later(lateMs, ::lands)
    }

    /** The panel closed the microphone under a resting finger, and another one now lands on Talk. */
    private fun talkAgain() {
        if (spent && connected && call == null && talkCard == TalkCard.IDLE) pressTalk(view.fingerRests(), true, nowMs(), MotionEvent.ACTION_POINTER_DOWN)
    }
    private var spent = false

    private fun pressTalk(press: VoiceOwnerView.Press, free: Boolean, landedMs: Long, action: Int = MotionEvent.ACTION_DOWN) {
        touched(action, landedMs)
        if (!free) return note("the card takes no press")
        talkCard = TalkCard.STARTING
        // Panel Assistant is asked first, so a press can be over before the app hears of it.
        later(80) {
            if (press !== holding || talkCard != TalkCard.STARTING) return@later
            talkCard = TalkCard.LIVE
            view.cardAsks(press)
            pressRequests += press
            broadcast.talk { told ->
                note("the card is told $told")
                val word = JSONObject(told)
                if (told == PanelBroadcast.ENDED) { spent = finger; if (press === holding) talkCard = TalkCard.IDLE }
                else if (!word.getBoolean("ok")) {
                    pressRequests -= press
                    view.cardTold(press, word.getString("reason"))
                    if (press === holding) talkCard = TalkCard.IDLE
                } else view.cardTold(press, "")
            }
        }
        holding = press
    }
    private var holding: VoiceOwnerView.Press? = null

    private fun letGo() {
        if (!finger) return
        lands()
        finger = false
        spent = false
        view.fingerUp()
        touched(MotionEvent.ACTION_UP)
        when (talkCard) {
            TalkCard.LIVE -> {
                broadcast.close(PanelBroadcast.Cause.LET_GO)
                talkCard = TalkCard.FINISHING
                val finishing = holding
                later(1_500) { if (talkCard == TalkCard.FINISHING && holding === finishing) talkCard = TalkCard.IDLE }
            }
            TalkCard.STARTING -> talkCard = TalkCard.IDLE
            else -> Unit
        }
    }

    private fun broadcastAsked(id: Long) {
        val press = pressRequests.removeFirst()
        val handler = ++handlers
        note("Panel Assistant is asked to take a broadcast: $taking")
        val how = taking
        view.pressAsked(press, refused = how != Taking.AT_ONCE && how != Taking.SLOWLY, slow = how == Taking.SLOWLY)
        script(id) {
            delay(if (how == Taking.SLOWLY) 1_200 else 30)
            if (how == Taking.NEVER) return@script
            if (how == Taking.REFUSES) return@script result(id, success = false)
            presses[handler] = press
            view.pressTaken(press)
            result(id, handler)
            if (how != Taking.ENDS_IT) return@script
            delay(1_000)
            say(id, "end")
        }
    }

    private fun pageTicks() { if (pageCapture.active) page(pageCapture.tick()) }

    private fun page(decision: PageCaptureSession.Decision) {
        when (decision) {
            PageCaptureSession.Decision.GRANT -> {
                note("the page records")
                pageRecording = true
                pageBeganAt = nowMs()
                view.pageRecords(true)
                view.pageRecording()
            }
            PageCaptureSession.Decision.WAIT -> view.pageRecords(true)
            PageCaptureSession.Decision.REFUSE -> view.pageRecords(false)
            else -> Unit
        }
    }

    private fun pageStops() {
        if (pageRecording) note("the page stops") else pageCapture.end()
        pageRecording = false
        view.pageRecords(false, neverRecorded = pageCapture.active && nowMs() - pageBeganAt < PageCaptureSession.POLL_MS)
    }

    private fun pageGone() {
        landing = null
        broadcast.close(PanelBroadcast.Cause.OVER)
        link.left()
        pageStops()
        pageCapture.end()
        view.pageGone()
        talkCard = TalkCard.IDLE
    }

    // --- Calls. The incoming card repeats its ring until it leaves or somebody answers.
    private val main = Handler(Looper.getMainLooper())

    private inner class Ringing(val placedHere: Boolean) {
        val seen = view.callBegins(placedHere)
        var talks = false
        val links = linksWork
        val ends = object : SoundLink.Listener {
            override fun connected(id: String) { note("the call is connected"); view.callTold(seen, ended = false) }
            override fun ended(id: String, end: SoundLink.End) {
                note("the call ends: $end")
                view.callTold(seen, ended = true, byItself = end != SoundLink.End.HUNG_UP && end != SoundLink.End.LEFT)
                over(this@Ringing)
            }
        }
    }
    private var call: Ringing? = null
    private var linksWork = true
    private var otherSpeaks = false
    private var hidden: Hidden? = null
    private var socket: Socket? = null

    private inner class Hidden(val heard: (ShortArray) -> Unit, val from: VoiceOwnerView.Call?) : SoundLink.Page {
        override val messages = Channel<JSONObject>(Channel.UNLIMITED)
        var closed = false
        override fun tell(message: JSONObject) = Unit
        override fun sound(samples: ShortArray) = view.heard(Listener.CALL, madeAt(samples[0].toInt(), samples[1].toInt()), inCall = checkNotNull(from))
        override fun close() { closed = true; messages.close() }
    }

    private class Socket : AssistSocket {
        val inbound = Channel<String>(Channel.UNLIMITED)
        var closed = false
        override suspend fun receiveText() = inbound.receiveCatching().getOrNull()
        override suspend fun sendText(text: String) = Unit
        override suspend fun close() { closed = true }
    }

    private val link: SoundLink = SoundLink(
        scope = scope,
        microphone = pressed("conversation"),
        openPage = { heard ->
            Hidden(heard, call?.seen).also { page ->
                hidden = page
                if (call?.links == true) later(400) {
                    page.messages.trySend(JSONObject().put("type", "state").put("state", "connected"))
                    scope.launch { while (true) { page.heard(ShortArray(320)); delay(100) } }
                }
            }
        },
        connect = { if (connected) Socket().also { socket = it } else null },
        speaker = object : TalkBack {
            override fun play(voice: ByteArray) { otherSpeaks = true }
            override fun stop() { otherSpeaks = false }
        },
        ownSound = object : PcmConsumer {
            override fun onFrame(frame: PcmFrame) =
                view.heard(Listener.CALL, madeAt(frame.samples[0].toInt(), frame.samples[1].toInt()), inCall = call?.seen ?: checkNotNull(lastCall))
        },
        address = { null },
        carries = { true },
        appTapping = { false },
        silence = { coordinator.stopAssist() },
        dispatcher = dispatcher,
    )
    private var lastCall: VoiceOwnerView.Call? = null

    private fun over(ended: Ringing) {
        lastCall = ended.seen
        if (call === ended) {
            VoiceAttention.stopRinging()
            call = null
        }
        view.callOver(ended.seen)
    }

    private fun startCall(placedHere: Boolean) = Ringing(placedHere).also { started ->
        call = started
        later(30_000) { if (call === started && !started.talks) giveUp(started) }
    }

    /** The card ends it, whoever hung up. */
    private fun giveUp(ended: Ringing) {
        if (ended.placedHere || ended.talks) link.close(SoundLink.End.HUNG_UP)
        if (call === ended) over(ended)
    }

    private fun chimes(ringing: Ringing) {
        if (call !== ringing || ringing.talks) return
        VoiceAttention.ring(main)
        view.asked("chime", VoiceOwnerView.Says.CHIME)
        audio.submitNotification(this, null, critical = false) { true }
        later(3_000) { chimes(ringing) }
    }

    // --- The steps.

    private fun play(step: VoiceStep) {
        when (step) {
            is VoiceStep.Wait -> pass(step.ms.toLong())
            VoiceStep.WakeWord -> { view.wakeWordSaid(); says(word) }
            VoiceStep.SaysStop -> { view.stopBegins(); says("stop"); view.stopSaid() }
            VoiceStep.AssistButton -> tap {
                if (!enabled) return@tap // Home Assistant's own dialog opens.
                val refused = when (val result = coordinator.trigger()) {
                    is VoiceTestTrigger.Result.Refused -> result.reason
                    is VoiceTestTrigger.Result.Unavailable -> result.reason
                    else -> null
                }
                note(refused ?: "accepted")
                view.assistPressed(refused)
            }
            VoiceStep.TapsCard -> if (conversation.card != null) tap {
                val live = conversation.close()
                view.cardTapped(live)
                if (live) {
                    val ends = coordinator.endTurn()
                    scope.launch { ends() }
                }
            }
            VoiceStep.StopGesture -> { view.stopGesture(); coordinator.stopAssist() }
            is VoiceStep.HoldsTalk -> holdTalk(step.lateMs.toLong())
            VoiceStep.LetsGo -> letGo()
            is VoiceStep.Muted -> if (ownerMute != step.yes) {
                ownerMute = step.yes
                view.muted(step.yes)
                if (step.yes) {
                    broadcast.close(PanelBroadcast.Cause.MUTED)
                    link.close(SoundLink.End.MUTED)
                    // Only a new page takes the microphone from one that records.
                    if (pageCapture.active) pageGone()
                }
                coordinator.microphoneMuteChanged()
            }
            is VoiceStep.Lit -> if (lit != step.yes) {
                lit = step.yes
                if (lit) {
                    VoiceAttention.haloChanged = {}
                    if (call?.let { !it.placedHere && !it.talks } == true) VoiceAttention.ring(main)
                } else {
                    VoiceAttention.haloChanged = null
                    VoiceAttention.stopRinging()
                    landing = null
                    view.dashboardLeft(finger)
                    broadcast.fingerGone()
                    link.left()
                }
            }
            is VoiceStep.VoiceOn -> if (enabled != step.yes) {
                enabled = step.yes
                view.voiceOn(step.yes)
                later(300) { coordinator.start(); voice.configurationChanged() }
            }
            VoiceStep.Reload -> {
                view.dashboardLeft(finger)
                pageGone()
            }
            is VoiceStep.PageRecords -> when {
                !step.yes -> pageStops()
                lit && !ownerMute && !pageCapture.active -> page(pageCapture.request())
            }
            is VoiceStep.Connected -> if (step.yes) connect() else disconnect()
            VoiceStep.HomeAssistantRestarts -> { disconnect(); later(10_000, ::connect) }
            is VoiceStep.Answers -> answering = step.how
            is VoiceStep.Takes -> taking = step.how
            is VoiceStep.Announces -> if (connected && announcing == null) "a${ids++}".let { announce(it, "/$it", step.asks, VoiceOwnerView.Says.ANNOUNCEMENT) }
            VoiceStep.BroadcastArrives -> if (connected) {
                val name = "b${ids++}"
                view.asked(name, VoiceOwnerView.Says.BROADCAST)
                stream.accept(name, "Hall", broadcast = true)
                coordinator.announceStreamedMedia("/$name", name)
            }
            VoiceStep.TimerRings -> if (connected && !ringing) { ringing = true; ring() }
            is VoiceStep.LinksWork -> linksWork = step.yes
            VoiceStep.Calls -> if (connected && call == null && talkCard == TalkCard.IDLE) tap {
                if (!lit || finger) return@tap
                val placed = startCall(placedHere = true)
                if (!link.dial(placed.ends)) check(call == null)
            }
            VoiceStep.OtherAnswers -> call?.takeIf { it.placedHere && !it.talks }?.let {
                it.talks = true
                view.callAnswered(it.seen, links = it.links)
                ringing = false
                link.reach("camera.hall")
            }
            VoiceStep.CallArrives -> if (connected && call == null) chimes(startCall(placedHere = false))
            VoiceStep.AnswersCall -> call?.takeIf { !it.placedHere && !it.talks && lit }?.let {
                letGo()
                tap {
                    if (call !== it) return@tap
                    VoiceAttention.stopRinging()
                    it.talks = true
                    view.callAnswered(it.seen, links = true)
                    ringing = false
                    link.answer(it.ends)
                }
            }
            VoiceStep.Declines -> call?.takeIf { !it.placedHere && !it.talks }?.let(::giveUp)
            VoiceStep.HangsUp -> call?.takeIf { it.placedHere || it.talks }?.let(::giveUp)
            VoiceStep.OtherHangsUp -> call?.let(::giveUp)
            VoiceStep.AllEnds -> {
                ENDS.forEach(::play)
                view.mustBeQuiet()
            }
        }
    }

    private fun says(what: String) {
        saying = what
        pass(80)
        saying = null
    }

    private companion object {
        const val STARTS_AT_MS = 100_000L
        const val TICK_MS = 10L
        const val SOUND_MS = 2_500L

        val ENDS = listOf(
            VoiceStep.LetsGo, VoiceStep.OtherHangsUp, VoiceStep.PageRecords(false), VoiceStep.Muted(false), VoiceStep.Lit(true), VoiceStep.VoiceOn(true),
            VoiceStep.Connected(true), VoiceStep.Answers(Answering.PLAIN), VoiceStep.Takes(Taking.AT_ONCE), VoiceStep.StopGesture,
            // A timer may be between two rings.
            VoiceStep.Wait(2_500), VoiceStep.StopGesture, VoiceStep.Wait(16_000),
        )
    }
}
