package io.panelassistant.android.assist

import io.panelassistant.android.control.Broken

/*
 * What a panel's owner should see and hear from its voice assistant, its Broadcast button and its calls, in the owner's
 * words only: what was said, pressed and played, whose sound left the room, and which signs were on the screen. Nothing
 * here knows how the app decides.
 */

/** How Home Assistant answers the turns from now on. */
internal enum class Answering {
    PLAIN, AT_ONCE, SLOW, ASKS, NO_SPEECH, NO_SOUND, REFUSES, STARTS_LATE, NEVER_STARTS, NEVER_HEARS, NEVER_REPLIES,
}

/** How Panel Assistant takes a broadcast spoken here from now on. */
internal enum class Taking { AT_ONCE, SLOWLY, REFUSES, NEVER, ENDS_IT }

/** One thing that happens. What cannot happen at that moment, such as answering a call that does not ring, does nothing. */
internal sealed interface VoiceStep {
    data class Wait(val ms: Int) : VoiceStep
    data object WakeWord : VoiceStep
    data object SaysStop : VoiceStep
    data object AssistButton : VoiceStep
    data object TapsCard : VoiceStep
    /** The Stop Assist gesture. */
    data object StopGesture : VoiceStep
    /** A finger lands on Talk and rests; a busy dashboard hears of it [lateMs] after. */
    data class HoldsTalk(val lateMs: Int = 0) : VoiceStep
    data object LetsGo : VoiceStep
    data class Muted(val yes: Boolean) : VoiceStep
    data class Lit(val yes: Boolean) : VoiceStep
    data class VoiceOn(val yes: Boolean) : VoiceStep
    data object Reload : VoiceStep
    /** A page on the dashboard records, or stops. */
    data class PageRecords(val yes: Boolean) : VoiceStep
    data class Connected(val yes: Boolean) : VoiceStep
    data object HomeAssistantRestarts : VoiceStep
    data class Answers(val how: Answering) : VoiceStep
    data class Takes(val how: Taking) : VoiceStep
    /** Home Assistant says something, and [asks] an answer. */
    data class Announces(val asks: Boolean) : VoiceStep
    data object BroadcastArrives : VoiceStep
    data object TimerRings : VoiceStep
    /** Whether the sound link of a call placed here comes up. */
    data class LinksWork(val yes: Boolean) : VoiceStep
    data object Calls : VoiceStep
    data object OtherAnswers : VoiceStep
    data object CallArrives : VoiceStep
    data object AnswersCall : VoiceStep
    data object Declines : VoiceStep
    data object HangsUp : VoiceStep
    data object OtherHangsUp : VoiceStep
    /** Whoever and whatever is at it stops, and everything works; a while later all must be quiet. */
    data object AllEnds : VoiceStep
}

/** The panel at one moment. */
internal data class VoiceSeen(
    val atMs: Long,
    /** The microphone is open for a command. */
    val hearsCommand: Boolean,
    /** The tint at the edges and whether the dashboard is showing. */
    val halo: VoiceAttention.Halo?,
    val lit: Boolean,
    /** The conversation card, and whether it says that something is still going on. */
    val card: Boolean,
    val cardLive: Boolean,
    val thinkingSound: Boolean,
    /** The wake word would be heard now. */
    val wakeWord: Boolean,
    /** Anything at all holds the microphone. */
    val microphoneHeld: Boolean,
    /** Android's own mark that this app uses the microphone. */
    val androidMark: Boolean,
    /** The microphone is open for somebody else to hear. */
    val othersHear: Boolean,
    /** The notice that says so. */
    val microphoneNotice: Boolean,
    /** The Broadcast card says "Speak now". */
    val speakNow: Boolean,
    /** Something of a call is still open: its hidden page, its connection or the other end's voice. */
    val callOpen: Boolean,
)

/** Where a sound of this room can go. */
internal enum class Listener { HOME_ASSISTANT, ROOMS, CALL }

/** The rules. One instance follows one run, told of everything as it happens and shown the panel in between. */
internal class VoiceOwnerView(private val now: () -> Long) {
    /** The first rule broken. */
    var broken: Broken? = null
        private set
    /** What this run came through, so that a clean search cannot be one in which nothing happened. */
    val reached = sortedSetOf<String>()
    var pressesHeard = 0
        private set

    private fun broke(rule: String, detail: String) { if (broken == null) broken = Broken(rule, detail) }

    /** Something the owner is due by [by], unless [excused] has become true. */
    private class Due(val by: Long, val rule: String, val detail: String, val excused: () -> Boolean, val met: () -> Boolean)
    private val dues = mutableListOf<Due>()
    private fun due(within: Long, rule: String, detail: String, excused: () -> Boolean = { false }, met: () -> Boolean) {
        dues += Due(now() + within, rule, detail, excused, met)
    }

    // --- What the owner has set, and what is around the panel.
    private var voiceOn = true
    private var voiceSince = 0L
    private var muted = false
    private var mutedSince = 0L
    private var connected = true
    private var pageRecords = false

    /** One command, from the moment the panel listens. */
    private class Exchange(val at: Long) {
        var turn: Long? = null
        /** Since when it need not, and so may not, listen any more. */
        var heardAt: Long? = null
        var overAt: Long? = null
        /** Home Assistant has taken it. */
        var started = false
        /** The command has ended and nothing has come back for it. */
        var waits = false
        /** Something came in between, so whether it is seen through is open. */
        var disturbed = false
        var firstHeard: Long? = null
        var reply: Voice? = null
    }
    private var exchange: Exchange? = null
    private var lastExchangeOver = 0L
    /** When something happened after which the panel may start to listen; each lets it start once. */
    private val openings = mutableListOf<Long>()

    internal enum class Says { REPLY, ANNOUNCEMENT, RING, BROADCAST, CHIME }

    /** One thing the panel is asked to play. */
    private class Voice(val id: String, val what: Says, val asks: Boolean, val plays: Boolean, val at: Long) {
        /** Something came in between, so whether it is heard whole is open. */
        var disturbed = false
        /** The connection it came over has gone, and nobody waits for its receipt. */
        var lost = false
        /** Nobody else had the microphone when it was asked. */
        var mayListen = false
        var stoppedAt: Long? = null
        var startedAt: Long? = null
        var endedAt: Long? = null
        var whole = false
        var receipts = 0
        /** What Home Assistant was told, once it was. */
        var saidStopped: Boolean? = null
        /** The panel listened when it began, and so can hear "stop" over it. */
        var hearsStop = false
        val sounds get() = startedAt != null && endedAt == null
    }
    private val voices = linkedMapOf<String, Voice>()
    private var lastSoundAt = Long.MIN_VALUE / 2
    private val sounding get() = voices.values.filter { it.sounds }
    private val pending get() = voices.values.any { it.startedAt == null && it.endedAt == null && it.receipts == 0 && it.stoppedAt == null && now() - it.at < SOON_MS }

    /** One press of Talk on the Broadcast card. */
    class Press internal constructor(val at: Long) {
        internal var liftedAt: Long? = null
        /** Nothing stood in its way for as long as the finger rested. */
        internal var fair = false
        internal var askedAt: Long? = null
        internal var answered = false
        internal var takenAt: Long? = null
        /** Panel Assistant will not take it, or not to its end. */
        internal var refused = false
        /** Panel Assistant takes its time, and may take it only after the finger has gone. */
        internal var slow = false
        internal val heard = mutableListOf<Long>()
    }
    private var press: Press? = null
    private var lastPress: Press? = null

    /** One call, placed here or arriving. */
    class Call internal constructor(internal val placedHere: Boolean) {
        internal var talksAt: Long? = null
        internal var overAt: Long? = null
        internal var fair = false
        internal var opened = false
        internal var told = 0
        internal var heardAt: Long? = null
    }
    private var call: Call? = null

    /** The last moment at which anything but waiting for the wake word went on. */
    private var busyAt = now()
    private var lastSeen: VoiceSeen? = null
    private val quietFor get() = now() - busyAt

    private fun disturb() {
        voices.values.forEach { if (it.endedAt == null) it.disturbed = true }
        exchange?.disturbed = true
        press?.fair = false
    }

    /** Open: whether a call is heard when something else begins in the very moment in which it is answered. */
    private fun cutsIn() { call?.let { if (!it.opened && now() - (it.talksAt ?: 0L) < SOON_MS) it.fair = false } }

    // --- What the owner does.

    fun wakeWordSaid() {
        press?.fair = false
        cutsIn()
        openings += now()
        if (quietFor >= SETTLED_MS && lastSeen?.wakeWord == true && exchange == null && sounding.isEmpty() && !pending)
            dueToListen("the wake word starts a command", "said after ${quietFor}ms of quiet")
        busyAt = now()
    }

    private fun dueToListen(rule: String, detail: String) {
        val from = now()
        due(SOON_MS, rule, detail, { muted || !voiceOn || !connected || pageHolds || press != null || call != null || voices.values.any { it.at >= from } }) {
            (exchange?.at ?: -1) >= from
        }
    }

    /** The Assist button on the dashboard; [refused] says why nothing listens, as the panel shows it. */
    fun assistPressed(refused: String?) {
        if (refused == null) {
            reached += "Assist button"
            if (!connected) return due(SOON_MS, "the Assist button listens or says why not", "offline", { now() - voiceSince < SETTLED_MS || now() - mayBeOver < SOON_MS }) { lastSeen?.card == true }
            openings += now()
            cutsIn()
            return dueToListen("the Assist button listens or says why not", "accepted")
        }
        val true_ = when (refused) {
            VoiceAssistantCoordinator.MUTED_REASON -> muted
            VoiceAssistantCoordinator.BUSY_REASON -> exchange != null || sounding.isNotEmpty() || now() - lastSoundAt < SOON_MS || pending
            VoiceAssistantCoordinator.PAGE_REASON -> pageHolds || press != null || call?.talksAt != null
            else -> !voiceOn || quietFor < SETTLED_MS
        }
        if (!true_) broke("the Assist button listens or says why not", "it said \"$refused\"")
    }

    /** The sound that "stop" is said over. */
    private var stopping: Voice? = null

    /** "Stop" is being said. */
    fun stopBegins() {
        stopping = sounding.singleOrNull()?.takeIf { it.hearsStop && !muted && now() - checkNotNull(it.startedAt) >= STOP_HEARD_MS && it.what != Says.CHIME }
        disturb()
        // Open: "stop" while the panel thinks, or as a sound begins.
        mayBeOver = now()
    }

    /** It has been said. A sound that came to its own end meanwhile was not stopped. */
    fun stopSaid() {
        val one = stopping?.takeIf { it.endedAt == null || !it.whole } ?: return
        reached += "stop word"
        due(SOON_MS, "\"stop\" ends what is being said", one.id) { !one.sounds }
        stopped(one)
    }

    /** The exchange may have ended here without the rules saying so. */
    private var mayBeOver = Long.MIN_VALUE / 2

    fun stopGesture() {
        disturb()
        voices.values.filter { it.endedAt == null && it.what != Says.CHIME }.forEach(::stopped)
        over()
    }

    /** The conversation card was tapped away, perhaps [live], while its exchange went on. */
    fun cardTapped(live: Boolean) {
        mayBeOver = now()
        if (!live) return
        exchange?.reply?.let(::stopped)
        disturb()
        over()
    }

    private fun stopped(voice: Voice) {
        if (voice.stoppedAt == null) voice.stoppedAt = now()
        ringsOn(voice)
        if (voice === exchange?.reply) over()
    }

    fun muted(yes: Boolean) {
        if (muted == yes) return
        muted = yes
        busyAt = now()
        mutedSince = now()
        if (yes) {
            exchange?.let { if (it.heardAt == null) over() }
            voices.values.forEach { it.hearsStop = false }
            press?.fair = false
            call?.fair = false
        }
    }

    fun voiceOn(yes: Boolean) {
        if (voiceOn == yes) return
        voiceOn = yes
        busyAt = now()
        voiceSince = now()
        settleOff()
        offBy = 0L
        if (!yes) { disturb(); offBy = now() + VOICE_OFF_MS }
    }
    private var offBy = 0L

    /** Voice has been off for long enough to have ended everything it did. */
    private fun settleOff() {
        if (offBy == 0L || now() < offBy) return
        offBy = 0L
        over()
        disturb()
    }

    fun connected(yes: Boolean) {
        if (connected == yes) return
        connected = yes
        if (!yes) {
            disturb()
            over()
            voices.values.forEach { it.lost = true }
            call?.fair = false
        }
    }

    /** A page wants the microphone, or has done with it; one that [neverRecorded] may still be about to. */
    fun pageRecords(yes: Boolean, neverRecorded: Boolean = false) {
        if (yes) { press?.fair = false; call?.fair = false }
        if (pageRecords && !yes) pageLeavesBy = now() + if (neverRecorded) PAGE_BEGINS_MS else PAGE_LEAVES_MS
        pageRecords = yes
        if (!yes) pageRecording = false
        busyAt = now()
    }
    private var pageLeavesBy = 0L
    /** The panel only sees that a page has stopped once it has been silent for a while. */
    private val pageHolds get() = pageRecords || now() < pageLeavesBy

    fun pageGone() { pageRecords(false); pageLeavesBy = 0L }

    /** It has been given the microphone and uses it. */
    fun pageRecording() {
        pageRecording = true
        reached += "page records"
    }
    private var pageRecording = false

    private fun over() {
        val ended = exchange ?: return
        if (ended.heardAt == null) ended.heardAt = now()
        if (ended.overAt == null) { ended.overAt = now(); lastExchangeOver = now() }
        ended.waits = false
    }

    // --- What Home Assistant and the panel say to each other about a command.

    /** The panel shows that it listens. */
    fun listens() {
        val before = exchange
        if (before != null && before.overAt == null && !before.disturbed && before.reply?.asks != true && now() - mayBeOver > SOON_MS)
            broke("one command at a time", "it listened again while the command from ${before.at}ms went on")
        openings.removeAll { now() - it > SOON_MS }
        if (openings.isEmpty()) broke("the microphone opens only for a cause the owner can see", "it listens and nobody called for it")
        openings.clear()
        if (muted) broke("a mute is honoured", "it listens while muted")
        exchange = Exchange(now())
        reached += "listens"
        if (!connected) over()
    }

    fun asked(turn: Long) { exchange?.let { if (it.turn == null) it.turn = turn } }

    /** Home Assistant takes the command. */
    fun started(turn: Long) { of(turn)?.started = true }

    /** The panel tells Home Assistant that it wants no more of [turn]. */
    fun withdrawn(turn: Long) {
        val given = of(turn) ?: return
        val waited = now() - given.at
        if (given.overAt == null && !given.disturbed && voiceOn && !muted && (given.started && waited < LONGEST_TURN_MS || waited < STARTS_BY_MS))
            broke("a command that nothing disturbed is seen through", "given up after ${waited}ms")
        turnOver(turn)
    }

    private fun of(turn: Long) = exchange?.takeIf { it.turn == turn }

    fun commandHeard(turn: Long) {
        val spoken = of(turn) ?: return
        if (spoken.heardAt == null) spoken.heardAt = now()
        if (spoken.overAt == null) spoken.waits = true
        // Whoever speaks straight after the wake word is not cut off.
        if (spoken.overAt == null && (spoken.firstHeard ?: Long.MAX_VALUE) - spoken.at > FIRST_WORD_MS)
            broke("the first word reaches Home Assistant", "listening since ${spoken.at}ms, first sound of ${spoken.firstHeard}ms")
    }

    /** Home Assistant is done with [turn], whatever is still being said. */
    fun turnOver(turn: Long) {
        val done = of(turn) ?: return
        done.waits = false
        if (done.heardAt == null) done.heardAt = now()
        if (done.reply?.let { it.plays && it.endedAt == null } != true) over()
        turnsOver += turn
    }
    private val turnsOver = mutableSetOf<Long>()

    // --- What the panel is asked to play.

    /** Asked to play [id]; [turn] when it answers a command. [plays] is false for a sound that cannot be played. */
    fun asked(id: String, what: Says, asks: Boolean = false, plays: Boolean = true, turn: Long? = null) {
        if (turn != null && of(turn) == null) return
        disturb()
        cutsIn()
        if (turn == null && what != Says.CHIME) over()
        // What was asked before it may still be about to sound, and then takes the speaker back.
        val overtaken = what == Says.CHIME && pending
        val voice = Voice(id, what, asks, plays, now())
        voice.mayListen = quiet()
        voice.disturbed = overtaken || offBy != 0L || turn != null && now() - mayBeOver < SOON_MS
        voices[id] = voice
        val spoken = exchange
        if (turn != null && spoken != null) {
            spoken.waits = false
            if (spoken.heardAt == null) spoken.heardAt = now()
            spoken.reply = voice
            if (spoken.overAt != null) { voice.stoppedAt = spoken.overAt; return }
        }
        // Open: whether something is said at all with voice off.
        if (plays && voiceOn && what != Says.CHIME) due(STARTS_MS, "what is said is heard", "$id never sounded", { voice.disturbed }) { voice.startedAt != null }
        if (what == Says.ANNOUNCEMENT || what == Says.RING) {
            due(LONGEST_SOUND_MS, "Home Assistant learns that it was said", "$id got no receipt", { voice.lost || voice.receipts > 0 }) { false }
        }
    }

    fun soundStarts(id: String) {
        val voice = voices[id] ?: return broke("only what is current is heard", "$id sounds and nobody asked for it")
        val stoppedAt = voice.stoppedAt
        if (stoppedAt != null) broke("nothing sounds after it was stopped", "$id began ${now() - stoppedAt}ms after the stop")
        if (voice.startedAt != null && voice.what != Says.CHIME) broke("nothing is said twice", id)
        sounding.firstOrNull { it !== voice }?.let { broke("one voice at a time", "$id over ${it.id}") }
        voice.startedAt = now()
        voice.endedAt = null
        voice.hearsStop = !muted && !pageHolds && (lastSeen?.wakeWord == true || exchange != null && voice === exchange?.reply && voiceOn)
        reached += "sound: ${voice.what}"
    }

    fun soundEnds(id: String, whole: Boolean) {
        val voice = voices[id] ?: return
        voice.endedAt = now()
        voice.whole = whole
        lastSoundAt = now()
        if (!whole && !voice.disturbed && voice.stoppedAt == null) broke("what is said is heard whole", "$id was cut off after ${now() - checkNotNull(voice.startedAt)}ms")
        val answered = exchange
        if (answered != null && voice === answered.reply && answered.turn in turnsOver) over()
        if (whole && voice.asks && voice.stoppedAt == null) {
            openings += now()
            if (!voice.disturbed && voice.mayListen && voiceOn && quiet()) dueToListen("a question listens for its answer", id)
        }
    }

    /** Nobody else has the microphone. */
    private fun quiet() = !muted && !pageHolds && press == null && call == null && connected

    fun receipt(id: String, stopped: Boolean) {
        val voice = voices[id] ?: return
        voice.receipts++
        if (voice.receipts > 1) broke("Home Assistant learns that it was said", "$id got ${voice.receipts} receipts")
        voice.saidStopped = stopped
        ringsOn(voice)
    }

    /** The timer of a ring that is not reported stopped rings again. */
    private fun ringsOn(voice: Voice) {
        if (voice.what == Says.RING && voice.stoppedAt != null && voice.startedAt != null && voice.saidStopped == false)
            broke("a timer that was stopped rings no more", "${voice.id} was stopped and reported as played")
    }

    // --- A broadcast spoken here.

    fun fingerDown(cardFree: Boolean): Press {
        val made = Press(now())
        made.fair = cardFree && !muted && connected && !pageHolds && call == null && exchange == null &&
            sounding.isEmpty() && !pending && now() - lastSoundAt > SOON_MS && quietFor > 0
        press = made
        return made
    }

    /** Another finger beside one whose press the panel ended: nothing may be sent for it. */
    fun fingerRests() = Press(now()).also { it.liftedAt = it.at }

    fun fingerUp() {
        val done = press ?: return
        press = null
        lastPress = done
        done.liftedAt = now()
        val held = now() - done.at
        if (done.askedAt != null) due(SOON_MS, "a press is told what became of it", "asked at ${done.askedAt}ms") { done.answered }
        if (!done.fair || held < SPOKEN_MS) return
        due(SETTLE_PRESS_MS, "a press spoken into is heard", "held ${held}ms", { !connected || done.refused || done.slow && done.takenAt == null }) {
            // From the first word to the last, with nothing missing in between.
            done.heard.isNotEmpty() && done.heard.first() - done.at <= FIRST_WORD_PRESSED_MS && checkNotNull(done.liftedAt) - done.heard.last() <= LAST_WORD_MS &&
                done.heard.last() - done.heard.first() == (done.heard.size - 1) * FRAME_MS
        }
    }

    /** What Panel Assistant is going to make of it. */
    fun pressAsked(asked: Press, refused: Boolean, slow: Boolean) {
        asked.refused = refused
        asked.slow = slow
    }

    fun cardAsks(asking: Press) { asking.askedAt = now() }

    fun cardTold(asked: Press, word: String) {
        asked.answered = true
        val stood = when (word) {
            PanelBroadcast.MUTED -> muted || now() - mutedSince < SOON_MS
            PanelBroadcast.BUSY -> pageHolds || call != null || exchange != null || openings.any { now() - it < SOON_MS } || sounding.isNotEmpty() || now() - lastSoundAt < SOON_MS || pending
            PanelBroadcast.TOUCH -> asked.liftedAt != null
            PanelBroadcast.UNAVAILABLE -> asked.refused || asked.liftedAt != null || !connected
            else -> true
        }
        if (!stood) broke("a press is told what became of it", "it was told \"$word\"")
    }

    /** Panel Assistant took [taken]'s sound; one that had ended by then sends none. */
    fun pressTaken(taken: Press) { if (taken.liftedAt == null) taken.takenAt = now() }

    // --- A call.

    fun callBegins(placedHere: Boolean): Call = Call(placedHere).also { call = it }

    /** Somebody answers; [links] when the sound can get from one panel to the other. */
    fun callAnswered(answered: Call, links: Boolean) {
        answered.talksAt = now()
        answered.fair = links && !muted && !pageHolds && press == null && connected
        // Whatever is being said makes way.
        disturb()
        mayBeOver = now()
        reached += "call answered"
        due(if (links) CALL_OPENS_MS else CALL_GIVEN_UP_MS, "an answered call opens or is given up", "answered", { answered.overAt != null }) { answered.opened }
        due(CALL_OPENS_MS, "an answered call is heard", "answered", { answered.overAt != null || !answered.fair || muted }) { answered.heardAt != null }
    }

    /** The panel says that the call is connected, or has [ended], perhaps [byItself] with nobody hanging up. */
    fun callTold(told: Call, ended: Boolean, byItself: Boolean = false) {
        if (!ended) { told.opened = true; return }
        if (byItself && told.talksAt != null && told.fair) broke("an answered call is heard", "given up after ${now() - checkNotNull(told.talksAt)}ms")
        if (++told.told > 1) broke("the end of a call is told once", "told ${told.told} times")
    }

    fun callOver(ended: Call) {
        if (ended.overAt == null) ended.overAt = now()
        busyAt = now()
        lastCall = ended
        if (call === ended) call = null
    }
    private var lastCall: Call? = null

    /** The dashboard, or its page, is no longer in front of anybody: a press here is over, and so is a call that has begun here. */
    fun dashboardLeft(finger: Boolean) {
        if (finger) fingerUp()
        call?.let { if (it.talksAt != null) callOver(it) }
    }

    // --- What left the room.

    /** A sound made in the room at [madeAt] reached [who]: [turn]'s, [from] this press, or [inCall]. */
    fun heard(who: Listener, madeAt: Long, turn: Long? = null, from: Press? = null, inCall: Call? = null) {
        when (who) {
            Listener.HOME_ASSISTANT -> {
                val spoken = of(checkNotNull(turn)) ?: return broke("an old command sends nothing", "a sound of ${madeAt}ms for turn $turn")
                if (spoken.firstHeard == null) spoken.firstHeard = madeAt
                val until = spoken.heardAt
                if (madeAt < spoken.at - BEFORE_MS || until != null && madeAt > until + 2 * FRAME_MS)
                    broke("Home Assistant hears the room only during a command", "a sound of ${madeAt}ms, listening ${spoken.at} to ${until}ms")
            }
            Listener.ROOMS -> {
                val made = checkNotNull(from)
                reached += "broadcast heard"
                if (made.heard.isEmpty()) pressesHeard++
                made.heard += madeAt
                val until = made.liftedAt
                if (made.takenAt == null) broke("a press that ended before it was taken sends nothing", "a sound of ${madeAt}ms")
                if (madeAt < made.at || until != null && madeAt > until) broke("a press that ended sends nothing more", "a sound of ${madeAt}ms, held ${made.at} to ${until}ms")
            }
            Listener.CALL -> {
                val talks = checkNotNull(inCall)
                reached += "call heard"
                if (talks.heardAt == null) talks.heardAt = madeAt
                val from_ = talks.talksAt
                if (from_ == null || madeAt < from_ || talks.overAt != null) broke("a call hears the room only while it is answered", "a sound of ${madeAt}ms")
            }
        }
    }

    // --- What the panel shows.

    /** After everything that could go on was ended a while ago. */
    fun mustBeQuiet() { if (quietFor < SETTLED_MS) broke("all is quiet once everything has ended", "${lastSeen}") }

    fun look(seen: VoiceSeen) {
        val at = seen.atMs
        exchange?.let {
            if (it.heardAt == null && at - it.at > LONGEST_COMMAND_MS) it.heardAt = at
            if (it.overAt == null && (at - it.at > LONGEST_TURN_MS || !it.started && at - it.at > STARTS_BY_MS)) over()
        }
        settleOff()
        fun after(since: Long?) = since != null && at - since > SOON_MS
        val spoken = exchange
        if (spoken != null && after(spoken.overAt)) if (spoken.reply?.sounds != true) exchange = null
        val someSound = sounding.any { it.what != Says.CHIME } || at - lastSoundAt <= SOON_MS || pending

        if (muted && after(mutedSince) && (seen.hearsCommand || seen.othersHear || seen.microphoneNotice)) broke("a mute is honoured", "$seen")
        if (seen.hearsCommand && (spoken == null || after(spoken.heardAt))) broke("the microphone closes soon after the last thing that needed it", "still open for a command")
        val holds = press != null || lastPress?.let { !after(it.liftedAt) } == true || call?.talksAt != null || lastCall?.let { it.talksAt != null && !after(it.overAt) } == true
        if (seen.othersHear && !holds) broke("the microphone closes soon after the last thing that needed it", "still open for others")
        if (seen.microphoneNotice != seen.othersHear) broke("the notice says when others hear this room", "$seen")
        val ringing = seen.lit && call?.let { !it.placedHere && it.talksAt == null } == true
        val person = ringing || sounding.any { it.what == Says.BROADCAST }
        if (person && (seen.halo == null || seen.halo.breathing || seen.halo.color != 0xFFFF8A00.toInt())) broke("a Broadcast or ringing call shows steady orange", "$seen")
        if (!person && seen.halo?.breathing == false) broke("the steady glow ends with the person", "$seen")
        if (!ringing && seen.halo != null && exchange == null && !someSound && at - lastExchangeOver > SOON_MS && at - mayBeOver > SOON_MS) broke("no sign outlives its cause", "the glow")
        if (seen.cardLive && exchange == null && at - mayBeOver > SOON_MS && !someSound) broke("no sign outlives its cause", "the card still says that something goes on")
        if (seen.card && !seen.cardLive) { if (cardSince == null) cardSince = at } else cardSince = null
        if (cardSince?.let { at - it > CARD_LEAVES_MS } == true) broke("no sign outlives its cause", "the card stays")
        if (seen.thinkingSound && (spoken?.waits != true)) { if (thinkingSince == null) thinkingSince = at } else thinkingSince = null
        if (after(thinkingSince)) broke("no sign outlives its cause", "the thinking sound")
        sounding.firstOrNull { after(it.stoppedAt) }?.let { broke("nothing sounds after it was stopped", "${it.id} goes on") }
        if (seen.speakNow && !seen.othersHear) { if (deafSince == null) deafSince = at } else deafSince = null
        if (after(deafSince)) broke("the card says \"Speak now\" only while the rooms hear", "$seen")
        if (seen.callOpen && call?.talksAt == null && lastCall?.let { !after(it.overAt) } != true) broke("a call that is over releases everything", "$seen")

        val idle = exchange == null && !someSound && sounding.isEmpty() && press == null && !seen.othersHear && !pageHolds && !muted && voiceOn && call?.talksAt == null
        if (!idle) busyAt = at
        // The panel may first have to close what went before.
        if (idle && quietFor > REARMS_MS && !seen.wakeWord) broke("the wake word works again once all is quiet", "deaf after ${quietFor}ms")
        if (pageRecords && seen.wakeWord || pageRecording && (seen.othersHear || seen.hearsCommand)) broke("a page has the microphone to itself", "$seen")
        val unneeded = (!voiceOn && at - voiceSince > VOICE_OFF_MS + SOON_MS || muted && after(mutedSince)) && exchange == null && !someSound && !holds && at - mayBeOver > SOON_MS
        if (unneeded && seen.microphoneHeld) broke("the microphone closes soon after the last thing that needed it", "held with ${if (muted) "a mute" else "voice off"}")
        // Android lets nobody listen without its mark. With the assistant thinking it may stay a little longer.
        if (if (seen.androidMark) !seen.microphoneHeld && exchange == null && !someSound else seen.microphoneHeld) { if (markSince == null) markSince = at } else markSince = null
        if (after(markSince)) broke("Android's mark says when the microphone is used", "$seen")

        dues.removeAll { it.excused() || it.met() }
        dues.firstOrNull { at >= it.by }?.let { broke(it.rule, it.detail) }
        lastSeen = seen
    }
    private var cardSince: Long? = null
    private var thinkingSince: Long? = null
    private var deafSince: Long? = null
    private var markSince: Long? = null

    private companion object {
        /** What a person would still call at once. */
        const val SOON_MS = 300L
        /** A new listener lets its first second pass before it trusts itself. */
        const val SETTLED_MS = 1_500L
        const val REARMS_MS = 600L
        /** The panel does not take the first second and a half of its own sound for "stop". */
        const val STOP_HEARD_MS = 1_700L
        const val STARTS_MS = 1_000L
        const val LONGEST_SOUND_MS = 8_000L
        const val LONGEST_COMMAND_MS = 15_000L
        const val LONGEST_TURN_MS = 120_000L
        /** Home Assistant has this long to take a command, less a look's worth. */
        const val STARTS_BY_MS = 3_950L
        const val CARD_LEAVES_MS = 15_500L
        const val VOICE_OFF_MS = 300L
        const val PAGE_LEAVES_MS = 2_000L
        const val PAGE_BEGINS_MS = 10_300L
        const val FRAME_MS = 10L
        const val BEFORE_MS = 20L
        const val FIRST_WORD_MS = 30L
        /** The press that people speak into. */
        const val SPOKEN_MS = 1_100L
        const val FIRST_WORD_PRESSED_MS = 650L
        const val LAST_WORD_MS = 30L
        const val SETTLE_PRESS_MS = 1_000L
        const val CALL_OPENS_MS = 2_000L
        const val CALL_GIVEN_UP_MS = 13_000L
    }
}
