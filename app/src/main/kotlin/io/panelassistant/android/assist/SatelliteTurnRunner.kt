package io.panelassistant.android.assist

import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.VoiceTurn
import io.panelassistant.android.panelassistant.VoiceTurnEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One conversation turn as a Home Assistant voice satellite: the panel streams what it hears to Panel
 * Assistant, which runs the pipeline the panel named for the wake word, and plays the reply it is handed.
 *
 * The audio attaches before the turn is even requested, so the command said straight after the wake word
 * is buffered rather than lost while Home Assistant names the turn's binary handler; the session already
 * exists, so no connection or sign-in stands between the wake word and the first frame.
 */
internal class SatelliteTurnRunner(
    private val voice: PanelAssistantVoice,
    private val log: (String) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    /** The panel's own ceiling on listening, whatever Home Assistant's voice detection decides. */
    private val maxListenMs: Long = MAX_LISTEN_MS,
    /** And on the whole turn, reply included. */
    private val maxTurnMs: Long = MAX_TURN_MS,
    /**
     * How long Home Assistant has to start the turn, by naming its audio handler. Panel Assistant names it
     * before the pipeline runs, so a turn not started by then never will be.
     */
    private val maxStartMs: Long = MAX_START_MS,
    /**
     * When the panel's own chime sounds, `System.nanoTime()` base. What the microphone hears then is sent
     * as silence: the stream still starts at the wake word, but neither voice detection nor speech-to-text
     * hears the chime, which once turned a command into nonsense.
     */
    private val chime: () -> LongRange = { LongRange.EMPTY },
    /** Every event of the turn as it arrives, for the conversation shown on screen; never changes the audio. */
    private val onEvent: (VoiceTurnEvent) -> Unit = {},
) : AssistRunner {
    override suspend fun run(
        request: VoiceTurnRequest,
        attachAudio: (PcmConsumer) -> AutoCloseable,
        playback: AssistPlayback,
        onReply: (String) -> Unit,
    ): AssistOutcome {
        val turn = request.verificationTurn ?: voice.begin(
            request.wakeWordId, request.continued, request.pipelineId, claim = request.claim,
        )
            ?: return AssistOutcome(
                error = AssistError(CODE_UNAVAILABLE, "Panel Assistant is not connected"),
                turn = VoiceTurnRecord(null, null, VoiceTurnRecord.ERROR, CODE_UNAVAILABLE, null),
            )
        val listenStartNs = nanoTime()
        var listenMs: Long? = null
        var attachment: AutoCloseable? = null
        fun stopListening() {
            if (attachment != null && listenMs == null) listenMs = (nanoTime() - listenStartNs) / 1_000_000L
            attachment?.close()
            attachment = null
            turn.endAudio()
        }
        // What the owner's last-command view shows: what was heard, the reply, and how Home Assistant ended it.
        var heard: String? = null
        var reply: String? = null
        var replyFinal = false
        var ended: VoiceTurnEvent.End? = null
        // Nothing of a turn that ends this way is shown or sounded.
        var rejected = false
        var continueConversation = false
        var error: AssistError? = null
        // Whether Home Assistant has heard that the panel is done speaking for this turn.
        var reported = false
        try {
            attachment = attachAudio(measured(withoutChime(turn), request.heardAtNs))
            withTimeout(maxTurnMs) {
                if (request.claim != null) {
                    // Heard here too, so silent until Panel Assistant says which panel answers. With no word
                    // from it the panel answers by itself; a turn lost meanwhile only reports its failure, below.
                    val lost = withTimeoutOrNull(MAX_CLAIM_MS) { turn.awaitStart() } == false
                    val elsewhere = turn.failure == AssistError.DUPLICATE_WAKE_UP
                    if (elsewhere) log("wake word left to another panel in the room")
                    if (elsewhere || !lost && !request.answer()) {
                        rejected = true
                        return@withTimeout
                    }
                    turn.release()
                }
                var listenDeadline: Long? = nanoTime() + maxListenMs * 1_000_000L
                if (!withinStart(turn, (nanoTime() - listenStartNs) / 1_000_000L)) {
                    error = AssistError(CODE_NOT_STARTED, "Home Assistant did not start the voice turn")
                    return@withTimeout
                }
                while (true) {
                    val remainingMs = listenDeadline?.let { (it - nanoTime()) / 1_000_000L }
                    val event = if (remainingMs == null) {
                        turn.events.receive()
                    } else {
                        withTimeoutOrNull(remainingMs.coerceAtLeast(0L)) { turn.events.receive() }
                    }
                    // A rejected detection was never a command. Don't show a completed exchange.
                    if (event is VoiceTurnEvent.End && event.outcome == "wake_word_rejected") {
                        rejected = true
                        break
                    }
                    event?.let(onEvent)
                    when (event) {
                        null -> {
                            stopListening()
                            listenDeadline = null
                        }
                        VoiceTurnEvent.ListenEnd -> {
                            stopListening()
                            listenDeadline = null
                        }
                        is VoiceTurnEvent.Play -> {
                            stopListening()
                            listenDeadline = null
                            continueConversation = event.continueConversation
                            var stopped = false
                            try {
                                val stream = event.stream
                                // A streamed reply can start before Home Assistant knows whether it asks a
                                // question; its end says, and earlier releases send the same on both.
                                if (stream != null) {
                                    continueConversation = playback.playStream(stream)
                                } else {
                                    playback.play(event.url)
                                }
                            } catch (failed: AssistPlaybackException) {
                                stopped = failed.stopped
                                error = AssistError(failed.code, failed.message.orEmpty())
                            } finally {
                                // Home Assistant holds the satellite in "responding" until it hears this, a
                                // reply cut short by the stop word included.
                                voice.played(null, stopped = stopped)
                                reported = true
                            }
                        }
                        is VoiceTurnEvent.Failed -> error = error ?: AssistError(event.code, "The pipeline failed")
                        is VoiceTurnEvent.Reply -> {
                            // Each reply is the text so far; the final one is the agent's finished answer.
                            if (!replyFinal) reply = event.text
                            replyFinal = replyFinal || event.final
                            onReply(event.text)
                        }
                        is VoiceTurnEvent.Transcript -> heard = event.text
                        is VoiceTurnEvent.End -> {
                            ended = event
                            event.continueConversation?.let { continueConversation = it }
                            break
                        }
                    }
                }
            }
        } catch (_: TimeoutCancellationException) {
            error = AssistError(CODE_TIMEOUT, "The voice turn took too long")
        } catch (cancelled: CancellationException) {
            // Stopped once the command was heard: Home Assistant may already have begun the reply, and
            // holds the satellite in "responding" until it hears the panel will not play it.
            if (attachment == null && !reported) voice.played(null)
            throw cancelled
        } finally {
            attachment?.close()
            turn.close()
        }
        val failure = error
        if (rejected && failure == null) return AssistOutcome()
        val record = VoiceTurnRecord(
            heard = heard,
            reply = reply,
            // A failure after Home Assistant settled the intent (the reply's speech failing, say) still
            // ends the turn in error: its end event carries the intent's outcome, not the turn's.
            outcome = when {
                failure != null -> VoiceTurnRecord.ERROR
                ended?.outcome != null -> ended.outcome
                !reply.isNullOrBlank() -> VoiceTurnRecord.REPLIED
                else -> VoiceTurnRecord.NO_REPLY
            },
            code = if (failure != null && ended?.outcome != VoiceTurnRecord.ERROR) failure.code else ended?.code ?: failure?.code,
            listenMs = listenMs ?: if (attachment == null) null else (nanoTime() - listenStartNs) / 1_000_000L,
        )
        return AssistOutcome(
            continueConversation = continueConversation && failure == null, error = failure, turn = record, audio = turn.takeSentAudio(),
        )
    }

    /**
     * False when Home Assistant has not started [turn] within [maxStartMs] of the microphone opening, [waitedMs] of
     * which have gone: no longer than the turn keeps sound for. A turn it refused counts as started.
     */
    private suspend fun withinStart(turn: VoiceTurn, waitedMs: Long): Boolean =
        withTimeoutOrNull(maxStartMs - waitedMs) { turn.awaitStart() } != null

    private fun withoutChime(consumer: PcmConsumer): PcmConsumer = object : PcmConsumer {
        override fun onFrame(frame: PcmFrame) {
            consumer.onFrame(
                if (frame.timestampNs in chime()) PcmFrame(ShortArray(frame.samples.size), frame.sampleRate, frame.timestampNs) else frame,
            )
        }

        override fun onDropped(count: Int) = consumer.onDropped(count)
    }

    /** Logs, once, how long after the wake word the first command audio reached the turn. */
    private fun measured(consumer: PcmConsumer, heardAtNs: Long): PcmConsumer {
        if (heardAtNs == 0L) return consumer
        return object : PcmConsumer {
            @Volatile
            private var first = true

            override fun onFrame(frame: PcmFrame) {
                if (first) {
                    first = false
                    log("voice command audio attached ${(frame.timestampNs - heardAtNs) / 1_000_000L} ms after the wake word")
                }
                consumer.onFrame(frame)
            }

            override fun onDropped(count: Int) = consumer.onDropped(count)
        }
    }

    companion object {
        const val CODE_UNAVAILABLE = "unavailable"
        const val CODE_TIMEOUT = "timeout"
        const val CODE_NOT_STARTED = "not_started"
        const val MAX_START_MS = 4_000L

        /** Panel Assistant decides within 250 ms of the first panel's claim; the rest is the network's. */
        const val MAX_CLAIM_MS = 1_000L
        const val MAX_LISTEN_MS = 15_000L
        const val MAX_TURN_MS = 120_000L
    }
}
