package io.panelassistant.android.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamGrant
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStreamPeer
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** The native calls the voice player makes: [SendspinNative] on a panel, a fake in tests. */
internal interface SendspinApi {
    val available: Boolean
    fun create(stateDir: String, name: String, softwareVersion: String, requiredLeadMs: Int): Long
    fun clientId(handle: Long): String
    fun connect(handle: Long, url: String)
    fun loop(handle: Long)

    /** Loop thread only: returns once [loop] has work or [wake] is called, or after [timeoutMs]. */
    fun awaitWork(handle: Long, timeoutMs: Int)

    /** Ends [awaitWork] and [takeOutbound], or the next call of each if none is waiting. */
    fun wake(handle: Long)
    fun nextEvent(handle: Long): Int

    /** Inbound receive timestamp of the event just popped on the loop thread. */
    fun lastEventReceivedUs(handle: Long): Long = 0L
    fun serverId(handle: Long): String?
    fun read(handle: Long, buffer: ByteBuffer, maxBytes: Int, waitMs: Int): Int
    fun played(handle: Long, frames: Int, finishUs: Long)
    fun nowUs(): Long
    fun destroy(handle: Long)
    fun writeRecord(stateDir: String, serverId: String, psk: ByteArray): Boolean

    /** The library's next request: `[type, transport id (4 bytes, big-endian), payload]`, or null after [timeoutMs] or a [wake]. */
    fun takeOutbound(handle: Long, timeoutMs: Int): ByteArray?

    /** The connection [transportId] opened, received a message or closed ([type]: OPEN, TEXT, BINARY, CLOSE). */
    fun deliver(handle: Long, transportId: Int, type: Int, data: ByteArray?, receiveUs: Long)
}

/** The JNI surface of `libhapaneld_sendspin.so` (app/src/main/cpp/sendspin). */
internal object SendspinNative : SendspinApi {
    /** True once the library loaded; attempted on first use, never at class init. */
    override val available: Boolean by lazy {
        try {
            System.loadLibrary("hapaneld_sendspin")
            true
        } catch (error: Throwable) {
            Log.i(VoiceStreamPlayer.TAG, "libhapaneld_sendspin not loadable on this ABI: no synchronised voice", error)
            false
        }
    }

    @JvmStatic external fun nCreate(stateDir: String, name: String, softwareVersion: String, requiredLeadMs: Int): Long
    @JvmStatic external fun nClientId(handle: Long): String
    @JvmStatic external fun nConnect(handle: Long, url: String)
    @JvmStatic external fun nLoop(handle: Long)
    @JvmStatic external fun nAwaitWork(handle: Long, timeoutMs: Int)
    @JvmStatic external fun nWake(handle: Long)
    @JvmStatic external fun nNextEvent(handle: Long): Int
    @JvmStatic external fun nLastEventReceivedUs(handle: Long): Long
    @JvmStatic external fun nServerId(handle: Long): String?
    @JvmStatic external fun nRead(handle: Long, buffer: ByteBuffer, maxBytes: Int, waitMs: Int): Int
    @JvmStatic external fun nPlayed(handle: Long, frames: Int, finishUs: Long)
    @JvmStatic external fun nNowUs(): Long
    @JvmStatic external fun nDestroy(handle: Long)
    @JvmStatic external fun nWriteRecord(stateDir: String, serverId: String, psk: ByteArray): Boolean
    @JvmStatic external fun nTakeOutbound(handle: Long, timeoutMs: Int): ByteArray?
    @JvmStatic external fun nDeliver(handle: Long, transportId: Int, type: Int, data: ByteArray?, receiveUs: Long)

    override fun create(stateDir: String, name: String, softwareVersion: String, requiredLeadMs: Int) =
        nCreate(stateDir, name, softwareVersion, requiredLeadMs)
    override fun clientId(handle: Long) = nClientId(handle)
    override fun connect(handle: Long, url: String) = nConnect(handle, url)
    override fun loop(handle: Long) = nLoop(handle)
    override fun awaitWork(handle: Long, timeoutMs: Int) = nAwaitWork(handle, timeoutMs)
    override fun wake(handle: Long) = nWake(handle)
    override fun nextEvent(handle: Long) = nNextEvent(handle)
    override fun lastEventReceivedUs(handle: Long) = nLastEventReceivedUs(handle)
    override fun serverId(handle: Long) = nServerId(handle)
    override fun read(handle: Long, buffer: ByteBuffer, maxBytes: Int, waitMs: Int) = nRead(handle, buffer, maxBytes, waitMs)
    override fun played(handle: Long, frames: Int, finishUs: Long) = nPlayed(handle, frames, finishUs)
    override fun nowUs() = nNowUs()
    override fun destroy(handle: Long) = nDestroy(handle)
    override fun writeRecord(stateDir: String, serverId: String, psk: ByteArray) = nWriteRecord(stateDir, serverId, psk)
    override fun takeOutbound(handle: Long, timeoutMs: Int) = nTakeOutbound(handle, timeoutMs)
    override fun deliver(handle: Long, transportId: Int, type: Int, data: ByteArray?, receiveUs: Long) =
        nDeliver(handle, transportId, type, data, receiveUs)

    const val EVENT_STREAM_START = 1
    const val EVENT_STREAM_END = 2

    /** Bridge request and delivery types (`transport/bridge.h`). */
    const val OPEN = 1
    const val TEXT = 2
    const val BINARY = 3
    const val CLOSE = 4
}

/**
 * One live native client. Threads other than the library's loop thread (the stream writers and the session
 * link) make every native call through [call]; [destroy] marks the client gone, waits for any such call in
 * flight to return, and only then frees it. A call after that is refused and returns its fallback, so a
 * writer that outlives its session can never reach freed native state.
 */
internal class SendspinHandle(private val raw: Long, private val free: (Long) -> Unit) {
    private val lock = Object()
    private var users = 0
    private var destroyed = false

    fun <T> call(refused: T, block: (Long) -> T): T {
        synchronized(lock) {
            if (destroyed) return refused
            users++
        }
        try {
            return block(raw)
        } finally {
            synchronized(lock) { if (--users == 0) lock.notifyAll() }
        }
    }

    fun destroy() {
        synchronized(lock) {
            if (destroyed) return
            destroyed = true
            while (users > 0) lock.wait()
        }
        free(raw)
    }
}

/** The speaker one stream plays on: an [AudioTrack] on a panel, a recorder in tests. */
internal interface VoiceOutput {
    fun play()

    /** Writes without blocking; returns the bytes taken (0 while the buffer is full) or a negative error. */
    fun write(data: ByteArray, offset: Int, length: Int): Int
    fun pause()
    fun flush()
    fun stop()
    fun release()

    /** Frames played so far. */
    fun playedFrames(): Long

    /**
     * The monotonic time at which the last of the [written] frames will have been presented, or null while
     * the output cannot tell yet.
     */
    fun finishNs(written: Long, rate: Int): Long?
}

/**
 * When frames written to an output will be presented, from the output's own timestamps.
 *
 * The library aligns every chunk against the times it is told, and treats a step of 5 ms or more as lost
 * sync: it cuts audio or inserts silence. So this tells nothing until two successive timestamps agree with
 * each other at the stream's rate, and then only times on that one timeline. A cold output has no
 * timestamp at first, and Android's first one is often a placeholder (the current time against a position
 * that has not moved yet); estimating meanwhile, without the output's latency, cut 130-140 ms of speech
 * early in most replies on a Sonoff panel when the real timestamps arrived. A reading that disagrees with the one
 * before it is not followed, and the last agreeing one is extrapolated instead. An output that never gives
 * an agreeing pair within [NO_TIMESTAMP_LIMIT_NS] falls back to the playback head, so it still plays.
 */
internal class PresentationClock(private val rate: Int) {
    private var lastFrames = -1L
    private var lastNs = 0L
    private var anchorFrames = -1L
    private var anchorNs = 0L
    private var firstNs = -1L

    /**
     * When the last of [written] frames will have been presented, given the output's latest timestamp
     * ([stampFrames] presented at [stampNs], or null when it has none), its playback head and the time now.
     */
    fun finishNs(written: Long, stampFrames: Long?, stampNs: Long, headFrames: Long, nowNs: Long): Long? {
        if (firstNs < 0) firstNs = nowNs
        if (stampFrames != null) {
            if (stampFrames > lastFrames && lastFrames >= 0 &&
                kotlin.math.abs(stampNs - (lastNs + framesToNs(stampFrames - lastFrames))) <= AGREE_NS
            ) {
                anchorFrames = stampFrames
                anchorNs = stampNs
            }
            lastFrames = stampFrames
            lastNs = stampNs
        }
        return when {
            anchorFrames >= 0 -> anchorNs + framesToNs(written - anchorFrames)
            nowNs - firstNs >= NO_TIMESTAMP_LIMIT_NS -> nowNs + framesToNs(written - headFrames)
            else -> null
        }
    }

    private fun framesToNs(frames: Long) = frames * NANOS_PER_SECOND / rate

    companion object {
        private const val NANOS_PER_SECOND = 1_000_000_000L

        /** Below the library's 5 ms hard-sync threshold. */
        const val AGREE_NS = 2_000_000L
        /** Inside the stream's lead: a time first told this late still comes before its first audio. */
        const val NO_TIMESTAMP_LIMIT_NS = 400_000_000L
    }
}

/**
 * [VoiceOutput] on an [AudioTrack] with the attributes today's speech uses, so the same volume applies.
 *
 * Android starts a track only once its buffer is full, so by default the sound begins a whole buffer late.
 * With [startMs] it begins once that much is written, and the buffer, at least [bufferMs], opens up afterwards.
 */
internal class AudioTrackOutput(
    rate: Int,
    channels: Int,
    bufferMs: Int = 100,
    startMs: Int? = null,
    private val gain: () -> Float = io.panelassistant.android.audio.SpeechGain::forStream,
) : VoiceOutput {
    private val stamp = AudioTimestamp()
    private val clock = PresentationClock(rate)
    private val track: AudioTrack = run {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuffer = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(mask).build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE)
            .setBufferSizeInBytes(maxOf(minBuffer, rate / 10 * channels * 2 * bufferMs / 100))
            .build()
    }
    /** The whole buffer, until it has been opened up. */
    private var held: Int? = startMs?.let {
        val whole = track.bufferSizeInFrames
        track.setBufferSizeInFrames(rate * it / 1_000)
        whole
    }

    override fun play() {
        // Streamed replies and announcements follow adaptive volume, read as each starts; chimes do not.
        track.setVolume(gain())
        track.play()
    }
    override fun write(data: ByteArray, offset: Int, length: Int): Int {
        held?.takeIf { playedFrames() > 0 }?.let {
            track.setBufferSizeInFrames(it)
            held = null
        }
        return track.write(data, offset, length, AudioTrack.WRITE_NON_BLOCKING)
    }
    override fun pause() = track.pause()
    override fun flush() = track.flush()
    override fun stop() = track.stop()
    override fun release() = track.release()
    override fun playedFrames() = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    override fun finishNs(written: Long, rate: Int): Long? {
        val stamped = track.getTimestamp(stamp) && stamp.framePosition > 0
        return clock.finishNs(written, stamp.framePosition.takeIf { stamped }, stamp.nanoTime, playedFrames(), System.nanoTime())
    }
}

/**
 * The panel's synchronised voice player: a Sendspin client (the vendored sendspin-cpp, player role only)
 * that Panel Assistant alone can drive, carried inside the Panel Assistant session.
 *
 * It has no listener, no socket of its own and no unpaired access. Each session that grants
 * `voice_stream_session` writes that server's pairing record into the client's app-private store and
 * connects the client over the session: the library's outbound messages go to the session's sender, and
 * the `sendspin` frames Panel Assistant sends on the session are handed to the library in session order,
 * never dropped or reordered (the Noise counters depend on it). The client checks that the server it
 * reached is the one granted; the session's end disconnects it. Its keypair is generated and kept by the
 * library in the same store.
 *
 * The speaker opens when the admitted stream has audio. `stream/end` lets what
 * was written play out, and the speaker is released. While it plays, the presentation time of every
 * buffer goes back to the library, which aligns the audio to Panel Assistant's clock. [retire] silences
 * the writers of a particular announcement, including a START still queued inside the library.
 *
 * One thread runs the library's main loop (the library requires its start, loop and stop on one thread),
 * one carries outbound requests, one delivers inbound frames, and one per stream feeds the speaker.
 */
internal class VoiceStreamPlayer(
    private val stateDir: File,
    private val name: () -> String,
    private val softwareVersion: String,
    private val native: SendspinApi = SendspinNative,
    private val openOutput: (rate: Int, channels: Int) -> VoiceOutput = ::AudioTrackOutput,
    private val writerJoinMs: Long = WRITER_JOIN_MS,
    /** Whether the speaker can be heard at all: not muted, and neither the volume nor the speech gain at zero. */
    private val audible: () -> Boolean = { true },
) : PanelAssistantVoiceStreamPeer {
    /**
     * One task at a time, each running a native client from start to stop. Its thread ends when no task is
     * left, so a player whose service has gone keeps none.
     */
    private val loop = ThreadPoolExecutor(1, 1, LOOP_IDLE_MS, TimeUnit.MILLISECONDS, LinkedBlockingQueue()) { runnable ->
        Thread(runnable, "sendspin-loop")
    }.apply { allowCoreThreadTimeOut(true) }

    /** Bumped by every [open] and [close]; a session's loop runs while the value it started with is current. */
    private val session = AtomicLong()

    /** The current native client's frame queue, output permission, and ownership history, guarded by [streams]. */
    private var inbound: InboundSession? = null

    @Volatile private var muted = false

    /** The stream playing now; replaced under [streams] so a [mute] cannot miss a stream starting. */
    @Volatile private var current: StreamWriter? = null
    /** Writers can keep consuming native PCM after releasing their speaker. */
    private val streams = mutableListOf<StreamWriter>()

    private class Inbound(val text: Boolean, val data: ByteArray, val receiveUs: Long)

    /** [broadcast]: a person is speaking on this stream, so a quiet voice is lifted. */
    private class OutputPermission(val streamId: String, val broadcast: Boolean)

    private class InboundSession {
        val frames = LinkedBlockingQueue<Inbound>()

        /** The native client, once created, so [wake] can reach it; guarded by [streams]. */
        var handle: SendspinHandle? = null
        private val owners = ArrayDeque<FrameOwner>()
        private val pendingRetirements = LinkedHashSet<String>()
        private val declinedOutputs = LinkedHashSet<String>()
        private val silentOutputs = LinkedHashSet<String>()
        var pendingPermission: OutputPermission? = null
        var outputPermission: OutputPermission? = null
        private var lastReceiveUs = 0L
        var attributed = false
            private set

        fun receive(text: Boolean, data: ByteArray, nowUs: Long, streamId: String?, attributed: Boolean) {
            // Even adjacent deliveries in the same microsecond need distinct ownership boundaries.
            lastReceiveUs = maxOf(nowUs, lastReceiveUs + 1)
            this.attributed = this.attributed || attributed
            if (this.attributed && (owners.isEmpty() || owners.last().streamId != streamId)) {
                val retired = streamId != null && pendingRetirements.remove(streamId)
                owners.addLast(FrameOwner(streamId, lastReceiveUs, retired))
                if (owners.size > STREAM_HISTORY_SIZE) owners.removeFirst()
            }
            frames.add(Inbound(text, data, lastReceiveUs))
        }

        fun owner(receivedUs: Long): FrameOwner? = owners.lastOrNull { it.sinceUs <= receivedUs }

        fun ended(streamId: String, declined: Boolean) {
            owners.lastOrNull { it.streamId == streamId }?.ended = true
            if (declined) {
                declinedOutputs.add(streamId)
                if (declinedOutputs.size > STREAM_HISTORY_SIZE) declinedOutputs.remove(declinedOutputs.first())
                retire(streamId)
            }
        }

        fun outputDeclined(streamId: String): Boolean = streamId in declinedOutputs

        fun openedSilent(streamId: String) {
            silentOutputs.add(streamId)
            if (silentOutputs.size > STREAM_HISTORY_SIZE) silentOutputs.remove(silentOutputs.first())
        }

        fun outputSilent(streamId: String): Boolean = streamId in silentOutputs

        fun nativeEnded(streamId: String): Boolean = owners.lastOrNull { it.streamId == streamId }?.ended == true

        fun endedOrRetired(streamId: String): Boolean =
            streamId in pendingRetirements || owners.lastOrNull { it.streamId == streamId }?.let { it.ended || it.retired } == true

        fun retire(streamId: String) {
            if (pendingPermission?.streamId == streamId) pendingPermission = null
            if (outputPermission?.streamId == streamId) outputPermission = null
            var known = false
            owners.forEach {
                if (it.streamId == streamId) {
                    it.retired = true
                    known = true
                }
            }
            if (known) return
            pendingRetirements.add(streamId)
            if (pendingRetirements.size > STREAM_HISTORY_SIZE) pendingRetirements.remove(pendingRetirements.first())
        }
    }

    private class FrameOwner(val streamId: String?, val sinceUs: Long, var retired: Boolean) {
        var ended = false
    }

    @Volatile private var identity: String? = null
    private var identityResolved = false

    @Synchronized
    override fun clientId(): String? {
        if (identityResolved) return identity
        if (!native.available) {
            identityResolved = true
            return null
        }
        // start() provisions the keypair on first run; client_id() is readable only on the loop thread.
        identity = runCatching {
            loop.submit<String?> {
                stateDir.mkdirs()
                val handle = native.create(stateDir.path, name(), softwareVersion, 0)
                if (handle == 0L) return@submit null
                try {
                    native.clientId(handle).takeIf { it.length == CLIENT_ID_CHARS }
                } finally {
                    native.destroy(handle)
                }
            }.get()
        }.onFailure { Log.w(TAG, "voice stream identity unavailable: ${it.javaClass.simpleName}") }.getOrNull()
        // A failed start is retried at the next hello rather than withholding the stream until a restart.
        identityResolved = identity != null
        return identity
    }

    override fun open(grant: PanelAssistantVoiceStreamGrant, closed: () -> Unit, send: (frame: ByteArray, text: Boolean) -> Unit) {
        if (!native.available) return
        val incoming = InboundSession()
        val replaced: InboundSession?
        val mine = synchronized(streams) {
            streams.forEach { it.abort() }
            replaced = inbound
            inbound = incoming
            muted = false
            session.incrementAndGet()
        }
        wake(replaced)
        loop.execute { runSession(mine, grant, incoming, closed, send) }
    }

    /** Called on the session loop, in session order; stamped now, delivered by the inbound thread. */
    override fun receive(frame: ByteArray, text: Boolean) = receive(frame, text, null, attributed = false)

    override fun receive(frame: ByteArray, text: Boolean, streamId: String?) =
        receive(frame, text, streamId, attributed = true)

    private fun receive(frame: ByteArray, text: Boolean, streamId: String?, attributed: Boolean) {
        synchronized(streams) { inbound?.receive(text, frame, native.nowUs(), streamId, attributed) }
    }

    override fun permitOutput(streamId: String, broadcast: Boolean): () -> Unit {
        val permission = OutputPermission(streamId, broadcast)
        val permitted = synchronized(streams) {
            inbound?.takeUnless { it.outputDeclined(streamId) }?.also { it.pendingPermission = permission }
        }
        wake(permitted)
        return {
            synchronized(streams) {
                inbound?.let {
                    if (it.pendingPermission === permission) it.pendingPermission = null
                    if (it.outputPermission === permission) it.outputPermission = null
                }
            }
        }
    }

    override fun outputDeclined(streamId: String): Boolean =
        synchronized(streams) { inbound?.outputDeclined(streamId) != false }

    override fun outputSilent(streamId: String): Boolean =
        synchronized(streams) { inbound?.outputSilent(streamId) == true }

    override fun nativeEnded(streamId: String): Boolean =
        synchronized(streams) { inbound?.nativeEnded(streamId) == true }

    override fun retire(streamId: String) = retire(streamId, expected = null)

    private fun retire(streamId: String, expected: Long?) {
        synchronized(streams) {
            if (expected == null || session.get() == expected) inbound?.retire(streamId)
            streams.forEach {
                if (it.streamId == streamId && (expected == null || it.sessionId == expected)) it.silence()
            }
        }
    }

    override suspend fun awaitRetiredOutput() {
        while (synchronized(streams) { streams.any { it.retiredOutputPending } }) {
            delay(DRAIN_POLL_MS)
        }
    }

    override fun captureDrain(streamId: String): suspend () -> Unit {
        val mine = synchronized(streams) { session.get() }
        return {
            val drained = withTimeoutOrNull(LOCAL_END_LIMIT_MS) {
                while (!synchronized(streams) {
                    (session.get() != mine || inbound?.endedOrRetired(streamId) != false) &&
                        streams.none { it.sessionId == mine && it.streamId == streamId && it.canOwnOutput }
                }) {
                    delay(DRAIN_POLL_MS)
                }
                true
            }
            if (drained == null) {
                // A lost native END can leave a delayed START or live writer. Fence both before
                // yielding the announcement lane. A newer native session has different ownership.
                synchronized(streams) {
                    if (session.get() == mine) inbound?.ended(streamId, declined = true)
                    retire(streamId, mine)
                }
                while (synchronized(streams) {
                    streams.any { it.sessionId == mine && it.streamId == streamId && it.canOwnOutput }
                }) {
                    delay(DRAIN_POLL_MS)
                }
            }
        }
    }

    override fun mute() {
        synchronized(streams) {
            muted = true
            streams.forEach { it.silence() }
        }
    }

    override fun unmute() {
        muted = false
    }

    override fun close() {
        val closing = synchronized(streams) {
            streams.forEach { it.abort() }
            session.incrementAndGet()
            inbound.also { inbound = null }
        }
        wake(closing)
    }

    /**
     * Makes [target]'s loop look again at the session number and the output permission. Not called under
     * [streams]. Without a client there is nothing to wake: its loop has yet to make its first check.
     */
    private fun wake(target: InboundSession?) {
        val handle = synchronized(streams) { target?.handle }
        handle?.call(Unit) { native.wake(it) }
    }

    /** With nobody to read its frames the session takes none, and a reply is told its output is declined. */
    private fun notStarted(mine: Long, why: String) {
        Log.w(TAG, why)
        synchronized(streams) { if (session.get() == mine) inbound = null }
    }

    private fun runSession(mine: Long, grant: PanelAssistantVoiceStreamGrant, incoming: InboundSession, closed: () -> Unit, send: (ByteArray, Boolean) -> Unit) {
        if (session.get() != mine) return
        val psk = grant.psk()
        val written = try {
            native.writeRecord(stateDir.path, grant.serverId, psk)
        } finally {
            psk.fill(0)
        }
        if (!written) return notStarted(mine, "voice stream pairing record was not stored")
        val raw = native.create(stateDir.path, name(), softwareVersion, REQUIRED_LEAD_MS)
        if (raw == 0L) return notStarted(mine, "voice stream client did not start")
        val handle = SendspinHandle(raw, native::destroy)
        synchronized(streams) { incoming.handle = handle }
        var verified = false
        val link = SessionLink(handle, mine, incoming.frames, closed, send)
        try {
            link.start()
            native.connect(raw, SESSION_URL)
            Log.i(TAG, "voice stream connecting to Panel Assistant over the session")
            while (session.get() == mine) {
                // Activate admission between native event batches. Native EOF clears its PCM ring
                // before we see the event, so a grant arriving during this batch cannot salvage it.
                synchronized(streams) { incoming.outputPermission = incoming.pendingPermission }
                native.loop(raw)
                while (true) {
                    val event = native.nextEvent(raw)
                    if (event == 0) break
                    when (event and 0xF) {
                        SendspinNative.EVENT_STREAM_START -> {
                            val streamRate = (event ushr 8).takeIf { it > 0 } ?: DEFAULT_RATE
                            val channels = ((event ushr 4) and 0xF).takeIf { it > 0 } ?: CHANNELS
                            val receivedUs = native.lastEventReceivedUs(raw)
                            val writer = synchronized(streams) {
                                val owner = incoming.owner(receivedUs)
                                val streamId = owner?.streamId
                                val live = session.get() == mine
                                val stale = owner?.retired == true || owner?.ended == true
                                if (live && streamId != null && !stale) {
                                    // An unadmitted predecessor may have buffered its first PCM even after END.
                                    // A distinct native stream supersedes it and needs its own PCM reader.
                                    streams.forEach { earlier ->
                                        val earlierId = earlier.streamId
                                        if (earlier.sessionId == mine && earlierId != null && earlierId != streamId &&
                                            !earlier.outputPermitted
                                        ) {
                                            incoming.retire(earlierId)
                                            earlier.abort()
                                        }
                                    }
                                }
                                current?.finish()
                                StreamWriter(handle, streamRate, channels, mine, streamId).also {
                                    val unidentified = incoming.attributed && streamId == null
                                    if (muted || unidentified || stale || !live) it.silence()
                                    current = it
                                    streams += it
                                }
                            }
                            writer.start()
                        }
                        SendspinNative.EVENT_STREAM_END -> synchronized(streams) {
                            current?.let { writer ->
                                val streamId = writer.streamId
                                if (streamId != null && !writer.outputPermitted) {
                                    incoming.ended(streamId, declined = true)
                                    writer.abort()
                                } else {
                                    streamId?.let { incoming.ended(it, declined = false) }
                                    writer.finish()
                                }
                            }
                            current = null
                        }
                    }
                }
                if (!verified) {
                    val reached = native.serverId(raw)
                    if (reached != null) {
                        if (reached != grant.serverId) {
                            Log.w(TAG, "voice stream reached a server other than the one Panel Assistant named; disconnecting")
                            break
                        }
                        verified = true
                        Log.i(TAG, "voice stream connected")
                    }
                }
                // Reaching the server is not signalled, so that alone is polled for.
                native.awaitWork(raw, if (verified) IDLE_WAIT_MS else VERIFY_POLL_MS)
            }
        } catch (error: Throwable) {
            Log.w(TAG, "voice stream session failed: ${error.javaClass.simpleName}")
        } finally {
            val writers = synchronized(streams) {
                current = null
                if (session.get() == mine) inbound = null
                streams.filter { it.sessionId == mine }.onEach { it.abort() }
            }
            // An aborted writer stops feeding PCM promptly, but the speaker can still be releasing.
            // The handle waits for any native call in flight and refuses later ones, so a writer can
            // finish releasing the speaker after the client is destroyed.
            val stopping = writers.filter { it.join(writerJoinMs); it.isAlive }
            if (stopping.isNotEmpty()) Log.w(TAG, "voice output still stopping (${stopping.size}); its native calls are refused")
            link.stop()
            handle.destroy()
            Log.i(TAG, "voice stream disconnected")
        }
    }

    /**
     * Carries the library's connection over the session. The outbound thread takes the library's requests:
     * an open is answered at once (the session is already up), each message goes to the session's sender in
     * order, and a close is reported back. The inbound thread hands each frame Panel Assistant sent to the
     * library in the order the session received it; a delivery may wait while the library's inbound buffer
     * is full, which holds back only this queue, never the session loop.
     */
    private inner class SessionLink(
        private val handle: SendspinHandle,
        private val mine: Long,
        private val queue: LinkedBlockingQueue<Inbound>,
        private val closed: () -> Unit,
        private val send: (ByteArray, Boolean) -> Unit,
    ) {
        @Volatile private var transportId = 0
        @Volatile private var stopped = false
        private val live get() = !stopped && session.get() == mine

        private val outbound = Thread({
            while (live) {
                val request = handle.call(null) { native.takeOutbound(it, IDLE_WAIT_MS) } ?: continue
                if (request.size < HEADER_BYTES) continue
                val type = request[0].toInt()
                val id = ((request[1].toInt() and 0xFF) shl 24) or ((request[2].toInt() and 0xFF) shl 16) or
                    ((request[3].toInt() and 0xFF) shl 8) or (request[4].toInt() and 0xFF)
                when (type) {
                    SendspinNative.OPEN -> {
                        transportId = id
                        handle.call(Unit) { native.deliver(it, id, SendspinNative.OPEN, null, 0L) }
                    }
                    SendspinNative.TEXT, SendspinNative.BINARY -> if (id == transportId) {
                        send(request.copyOfRange(HEADER_BYTES, request.size), type == SendspinNative.TEXT)
                    }
                    SendspinNative.CLOSE -> if (id == transportId) {
                        transportId = 0
                        handle.call(Unit) { native.deliver(it, id, SendspinNative.CLOSE, null, 0L) }
                        Log.i(TAG, "voice stream connection closed by the player")
                        closed()
                    }
                }
            }
        }, "sendspin-out")

        private val inbound = Thread({
            try {
                while (live) {
                    val frame = queue.take()
                    val id = transportId
                    if (id == 0) {
                        Log.w(TAG, "voice stream frame before the connection opened; not delivered")
                        continue
                    }
                    val type = if (frame.text) SendspinNative.TEXT else SendspinNative.BINARY
                    handle.call(Unit) { native.deliver(it, id, type, frame.data, frame.receiveUs) }
                }
            } catch (_: InterruptedException) {
                // Stopping.
            }
        }, "sendspin-in")

        fun start() {
            outbound.start()
            inbound.start()
        }

        /** Ends both threads. Called before the client is destroyed, which waits for the outbound call. */
        fun stop() {
            stopped = true
            handle.call(Unit) { native.wake(it) }
            inbound.interrupt()
            outbound.join(writerJoinMs)
            inbound.join(writerJoinMs)
        }
    }

    /**
     * Feeds one stream to the speaker. Reads the library's aligned PCM, writes it to its own output and
     * reports each buffer's presentation time once the output can tell it; frames written before then are
     * reported together with the first time it gives, and meanwhile the library keeps priming the output
     * with silence. The output opens with the stream's first audio, and once open, short silence
     * (unreported) keeps its timeline live while the library has nothing. A silenced writer releases
     * the speaker and continues discarding PCM, which it reports as presented now.
     */
    private inner class StreamWriter(
        private val handle: SendspinHandle,
        private val rate: Int,
        private val channels: Int,
        val sessionId: Long,
        val streamId: String?,
    ) : Thread("sendspin-audio") {
        @Volatile private var finishing = false
        @Volatile private var aborted = false
        @Volatile private var silenced = false
        private val outputStart = Any()

        // Reserve before opening the track, so retirement also fences a factory call already in flight.
        @Volatile private var outputPending = false
        private var lift: BroadcastLift? = null

        private val retired get() = silenced || aborted
        // Read under streams so permission, reservation and retirement are ordered together.
        val outputPermitted get() = streamId == null ||
            (session.get() == sessionId && inbound?.outputPermission?.streamId == streamId)
        val canOwnOutput get() = outputPending || (!retired && outputPermitted)
        val retiredOutputPending get() = retired && outputPending

        fun finish() {
            finishing = true
        }

        fun abort() {
            synchronized(outputStart) {
                aborted = true
                finishing = true
            }
        }

        /** Stop playing this stream at once; the rest of it is discarded. */
        fun silence() {
            synchronized(outputStart) { silenced = true }
        }

        private fun reserveOutput(): Boolean {
            while (true) {
                synchronized(streams) {
                    if (retired) return false
                    // Keep this read buffered until the lane permits this stream and earlier writers release output.
                    val earlierOutput = streams.asSequence().takeWhile { it !== this }.any { it.canOwnOutput }
                    if (outputPermitted && !earlierOutput) {
                        if (streamId != null && channels == 1 && inbound?.outputPermission?.broadcast == true) lift = BroadcastLift(rate)
                        outputPending = true
                        return true
                    }
                }
                sleep(DRAIN_POLL_MS)
            }
        }

        private fun releaseOutput(output: VoiceOutput?, discard: Boolean): Boolean {
            if (output == null) return true
            if (discard) {
                runCatching { output.pause() }
                runCatching { output.flush() }
            }
            return runCatching { output.release() }.isSuccess
        }

        override fun run() {
            val frameBytes = channels * BYTES_PER_SAMPLE
            var output: VoiceOutput? = null
            var wroteSpeech = false
            var outputFailed = false
            try {
                val buffer = ByteBuffer.allocateDirect(rate / 50 * frameBytes) // up to 20 ms
                val bytes = ByteArray(buffer.capacity())
                val silence = ByteArray(rate / 100 * frameBytes) // 10 ms
                var written = 0L
                var unreported = 0
                var timed = false
                while (!finishing) {
                    val read = handle.call(0) { native.read(it, buffer, buffer.capacity(), READ_WAIT_MS) }
                    if (aborted) break
                    val frames = read / frameBytes
                    if (frames > 0 && output == null && reserveOutput()) {
                        val speaker = openOutput(rate, channels)
                        output = speaker
                        synchronized(outputStart) {
                            if (!silenced && !aborted) speaker.play()
                        }
                        if (streamId != null && !runCatching(audible).getOrDefault(true)) {
                            synchronized(streams) { if (session.get() == sessionId) inbound?.openedSilent(streamId) }
                        }
                    }
                    if (silenced) {
                        output?.let { releaseOutput(it, discard = true) }
                        output = null
                        outputPending = false
                        if (frames > 0) handle.call(Unit) { native.played(it, frames, native.nowUs()) }
                        buffer.clear()
                        continue
                    }
                    if (frames <= 0) {
                        output?.let {
                            written += writeFully(it, silence, silence.size) / frameBytes
                        }
                        continue
                    }
                    val speaker = output ?: break
                    buffer.get(bytes, 0, read)
                    buffer.clear()
                    lift?.apply(bytes, read)
                    val audible = !silent(bytes, read)
                    if (timed || audible) {
                        val count = writeFully(speaker, bytes, read)
                        if (audible && count >= frameBytes) wroteSpeech = true
                        written += count / frameBytes
                    } else {
                        // Until it is told a time, the library sends only priming silence, faster than
                        // real time and for as long as it waits; what the output cannot take at once is
                        // dropped (and reported played), so none of it queues ahead of the reply.
                        if (!silenced && !aborted) {
                            written += writeOutput(speaker, bytes, 0, read) / frameBytes
                        }
                    }
                    unreported += frames
                    val finishNs = speaker.finishNs(written, rate) ?: continue
                    timed = true
                    handle.call(Unit) { native.played(it, unreported, finishNs / 1_000L) }
                    unreported = 0
                }
                val speaker = output
                if (speaker != null && !aborted && !silenced) {
                    // A short silent tail keeps the output open through the last syllable, then what was
                    // written plays out before the speaker is released.
                    val tail = ByteArray(rate / 1_000 * TAIL_MS * frameBytes)
                    val tailEnd = written + writeFully(speaker, tail, tail.size) / frameBytes
                    // AudioTrack.stop() resets the frame counter, so observe drain while it is playing.
                    val deadline = System.nanoTime() + DRAIN_LIMIT_MS * 1_000_000L
                    while (!silenced && !aborted && System.nanoTime() < deadline && speaker.playedFrames() < tailEnd) {
                        sleep(DRAIN_POLL_MS)
                    }
                    if (!silenced && !aborted) {
                        check(speaker.playedFrames() >= written) { "speaker stopped advancing before the stream drained" }
                        speaker.stop()
                    }
                }
            } catch (error: Throwable) {
                outputFailed = true
                Log.w(TAG, "voice stream output failed: ${error.javaClass.simpleName}")
            } finally {
                val released = releaseOutput(output, discard = retired || outputFailed)
                synchronized(streams) {
                    if (streamId != null && session.get() == sessionId && (!wroteSpeech || outputFailed || !released)) {
                        inbound?.ended(streamId, declined = true)
                    }
                    outputPending = false
                    streams.remove(this)
                }
            }
        }

        private fun silent(data: ByteArray, length: Int): Boolean {
            for (i in 0 until length) if (data[i] != 0.toByte()) return false
            return true
        }

        /** Writes without blocking, waiting a moment while the output is full, so [abort] is seen at once. */
        private fun writeFully(output: VoiceOutput, data: ByteArray, length: Int): Int {
            var offset = 0
            while (offset < length && !aborted && !silenced) {
                val count = writeOutput(output, data, offset, length - offset)
                if (count == 0) sleep(WRITE_POLL_MS) else offset += count
            }
            return offset
        }

        private fun writeOutput(output: VoiceOutput, data: ByteArray, offset: Int, length: Int): Int =
            output.write(data, offset, length).also { count ->
                check(count >= 0) { "speaker write returned $count" }
            }
    }

    companion object {
        const val TAG = "ha-paneld/voice-stream"

        /** The URL the library logs for its one connection; nothing dials it. */
        private const val SESSION_URL = "panel-assistant://session"
        private const val CHANNELS = 1
        private const val DEFAULT_RATE = 24_000
        private const val BYTES_PER_SAMPLE = 2
        private const val CLIENT_ID_CHARS = 43
        private const val READ_WAIT_MS = 2
        private const val WRITE_POLL_MS = 2L
        private const val VERIFY_POLL_MS = 50

        /** Work and stops end these waits at once; this only bounds what a full native event ring could drop. */
        private const val IDLE_WAIT_MS = 10_000
        private const val TAIL_MS = 200

        /**
         * The lead the player asks Panel Assistant for between a stream's start and its first audio, so
         * the first audio is placed only once the output can say when it plays. Measured on 2026-10-16
         * (Shelly X2i, Sonoff NSPanel 86): the stream reached the panel up to about 190 ms after Panel
         * Assistant started it, its output gave agreeing timestamps 190-340 ms after that, then held
         * 216-230 ms ahead of now, and the library adds 50 ms of startup silence: 630-790 ms in six traced
         * starts on the X2i, one more over 800 ms. Below the lead, the start of the reply is cut.
         */
        const val REQUIRED_LEAD_MS = 1_000
        private const val DRAIN_LIMIT_MS = 1_500L
        private const val LOCAL_END_LIMIT_MS = DRAIN_LIMIT_MS * 2
        private const val DRAIN_POLL_MS = 10L
        private const val LOOP_IDLE_MS = 10L
        private const val WRITER_JOIN_MS = 2_000L
        private const val HEADER_BYTES = 5
        private const val STREAM_HISTORY_SIZE = 64

        /** The service's player: state beside the app's files, named for the device. */
        fun forService(context: android.content.Context, softwareVersion: String, audible: () -> Boolean) = VoiceStreamPlayer(
            stateDir = File(context.filesDir, "sendspin"),
            name = { android.os.Build.MODEL.orEmpty().ifBlank { "Panel" } },
            softwareVersion = softwareVersion,
            audible = audible,
        )
    }
}
