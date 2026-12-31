package io.panelassistant.android.camera

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The RTSP transport: a plain TCP listener on [port] whose clients each get an [RtspSession] and,
 * once they PLAY, a per-client RTP packetiser fed from the one encode session. Pure JVM so it runs
 * under the unit tests; Android supplies nothing it needs.
 *
 * It answers at two addresses, each with its own places and its own room sound: the camera's, while the camera
 * switch is on, and sound without a picture while [setSoundServed] says so.
 *
 * Ownership is the camera's, never the client's: a client's first describing request takes a stream lease from the
 * camera and its disconnect gives it back, so the camera and encoder open on the first client and
 * close on the last. Threads — one acceptor, and one reader plus one writer per client — are all owned
 * here and all torn down by [stop] or by the client going away; the service drain calls [stop] before
 * the camera owner stops.
 *
 * A slow client is shed, never waited for: each client's packet queue has a limit, and a client whose
 * queue reaches it is disconnected on the encoder's thread without that thread ever blocking on a
 * socket: the stream yields, the dashboard does not. A client that stops talking is dropped by the
 * read timeout, so a dead TCP peer cannot hold the camera open.
 */
class CameraRtspServer(
    private val port: Int = DEFAULT_PORT,
    source: () -> CameraStreamSource,
    private val maxClients: Int = MAX_CLIENTS,
    private val log: (String) -> Unit = {},
    private val queuePackets: Int = QUEUE_PACKETS,
    private val readTimeoutMs: Int = READ_TIMEOUT_MS,
    /** Accepted connections of any state, attached or not; enforced before a connection owns a thread. */
    private val maxConnections: Int = MAX_CONNECTIONS,
    private val maxBodyBytes: Int = MAX_BODY_BYTES,
    /**
     * Runs on a client's reader thread just after a DESCRIBE has adopted its grant and before the
     * DESCRIBE returns; a seam for tests that place a stream end exactly there. Production passes nothing.
     */
    private val afterAdoption: () -> Unit = {},
    audio: CameraAudioSource? = null,
    /** What [setSoundServed] serves, with no picture and no say for the camera. */
    sound: CameraAudioSource? = null,
    /** Where a talking client is heard, or null on a panel that cannot play it: then no client is offered the track. */
    private val talkBack: TalkBack? = null,
    /** Same monotonic origin as encoder PTS; Android supplies elapsed realtime. */
    private val clockUs: () -> Long = { System.nanoTime() / 1_000L },
    private val wallMs: () -> Long = System::currentTimeMillis,
    /** Tests pass a socket whose accept fails. */
    private val openSocket: () -> ServerSocket = ::ServerSocket,
) : CameraStreamTransport {

    private val lock = Any()
    private val random = SecureRandom()
    /** The listener's own state: the socket it bound, or null while it is binding or waiting to try again. */
    private var listener: Listener? = null
    private val clients = LinkedHashSet<Client>()
    private var nextClientId = 1
    private var stopped = false
    /** Whether each address is served; the port is open while either is. */
    private var cameraServed = false
    @Volatile private var soundServed = false
    private val callers = Callers(clockUs)

    /**
     * What one address serves. The two are independent: each has its own places, and one lease on its own room
     * sound that all its viewers share, so neither starts, ends or crowds out the other.
     */
    private inner class Address(val source: () -> CameraStreamSource, val audio: CameraAudioSource?) {
        /** Clients between their capacity check and their lease, so two simultaneous DESCRIBEs cannot both pass. */
        var attaching = 0
        private val audioLock = Any()
        val audioEpoch = java.util.concurrent.atomic.AtomicLong()
        private var audioLease: AutoCloseable? = null
        /** Set by the current lease's source when it stopped by itself; such a lease serves no viewer. */
        private var audioRetired: java.util.concurrent.atomic.AtomicBoolean? = null
        /** Set when a demand change kept the current lease: had its source's stop been told first, it was replaced. */
        private var audioKeptByDemand: java.util.concurrent.atomic.AtomicBoolean? = null

        /** Foreign capture calls never run under the client lock. One STREAM lease serves all viewers. */
        fun refreshAudio(): Unit = refreshAudio(retiredEpoch = null)

        /** [retiredEpoch] is set only by a source's own automatic replacement request: it acts only while that source is
         *  current, which [audioEpoch] proves, since every new lease and every drop advances it. */
        private fun refreshAudio(retiredEpoch: Long?): Unit = synchronized(audioLock) {
            if (retiredEpoch != null && (audioLease == null || audioEpoch.get() != retiredEpoch)) return@synchronized
            val wanted = synchronized(lock) { !stopped && clients.any { it.address === this && it.playing && it.session.audioRtpChannel != null && (it.pictureless || advertised.get() != null) } }
            if (!wanted) {
                synchronized(lock) { audioEpoch.incrementAndGet() }
                val retiring = audioLease
                audioLease = null
                audioRetired = null
                audioKeptByDemand = null
                runCatching { retiring?.close() }
            } else if (demandFindsNoLiveSource()) {
                // A source that stopped by itself is replaced here. One that had delivered audio, or that a demand
                // change found still standing before its stop was told (its source releases capture first), is
                // replaced at once, off its capture thread; one that stopped before any audio with no demand change
                // since waits for the next one, so an encoder that cannot start never loops.
                val silent = audioLease
                audioLease = null
                runCatching { silent?.close() }
                val epoch = synchronized(lock) { audioEpoch.incrementAndGet() }
                val retired = java.util.concurrent.atomic.AtomicBoolean(false)
                val delivered = java.util.concurrent.atomic.AtomicBoolean(false)
                val keptByDemand = java.util.concurrent.atomic.AtomicBoolean(false)
                val started = runCatching { audio?.start({ unit, ptsUs ->
                    delivered.set(true)
                    val targets = synchronized(lock) {
                        if (audioEpoch.get() == epoch) clients.filter { it.address === this && it.playing && it.session.audioRtpChannel != null } else emptyList()
                    }
                    if (this !== soundOnly) targets.forEach { it.sendAudio(unit, ptsUs, epoch) }
                    else {
                        val caller = callerAmong(targets)
                        val silence = ByteArray(unit.size) { MuLaw.SILENCE }
                        targets.forEach { it.sendAudio(if (it === caller) unit else silence, ptsUs, epoch) }
                    }
                }, {
                    retired.set(true)
                    if (delivered.get() || keptByDemand.get()) Thread({ refreshAudio(retiredEpoch = epoch) }, "camera-rtsp-audio-replace").apply { isDaemon = true }.start()
                }) }.onFailure { log("camera audio could not start: ${it.javaClass.simpleName}") }.getOrNull()
                if (audioEpoch.get() == epoch) {
                    audioLease = started
                    audioRetired = retired
                    audioKeptByDemand = keptByDemand
                } else runCatching { started?.close() }
            }
        }

        /** Under [audioLock]. Marks the standing lease as seen by this demand change BEFORE reading its stop, so of a
         *  stop told meanwhile and this change, at least one sees the other and the source is replaced. */
        private fun demandFindsNoLiveSource(): Boolean {
            audioKeptByDemand?.set(true)
            return audioLease == null || audioRetired?.get() == true
        }
    }

    /**
     * In a call the room goes to whoever is talking to it, and to nobody else on this port. go2rtc may bring a
     * caller's voice over a second connection that takes no sound, so then its latest that does hears the room.
     */
    private fun callerAmong(listening: List<Client>): Client? {
        val talker = callers.connection() as Client? ?: return null
        return talker.takeIf { it in listening } ?: listening.lastOrNull { it.host == talker.host }
    }

    private val camera = Address(source, audio)
    private val soundOnly = Address({ NoPicture }, sound)

    /**
     * The parameter sets a DESCRIBE is answered with and the encoder attempt that published them, as
     * one value so neither can be read without the other. The attempt is what makes each encoder effect
     * safe to apply outside the camera's lock: output from any other attempt is a superseded codec's.
     */
    private class Advertised(val sets: ParameterSets, val attempt: Long)

    private val advertised = AtomicReference<Advertised?>(null)
    @Volatile private var lastRtpTimestamp = 0L

    /** The port actually bound, for tests that listen on 0; waits briefly for the bind to settle. */
    val boundPort: Int?
        get() {
            val current = synchronized(lock) { listener } ?: return null
            runCatching { current.settled.await(BIND_WAIT_MS, TimeUnit.MILLISECONDS) }
            return current.current
        }

    override fun setListening(on: Boolean) {
        if (on) synchronized(lock) { cameraServed = true; listen() } else stopServing(camera)
    }

    /** Serves [RtspSession.SOUND_PATH] or ends it, whatever the camera does meanwhile. */
    fun setSoundServed(on: Boolean) {
        if (on) synchronized(lock) { soundServed = true; listen() } else stopServing(soundOnly)
    }

    /**
     * Under [lock]. Binding happens on the acceptor thread, never on the caller's: the owner flips the switch
     * from whichever thread delivered the configuration change, which may be Android's main thread.
     */
    private fun listen() {
        if (stopped || listener != null) return
        listener = Listener().also { it.thread.start() }
    }

    /** Ends [address], and the port with it unless the other one is still served there. */
    private fun stopServing(address: Address, joinMs: Long = 0L) {
        val current: Listener?
        val open: List<Client>
        synchronized(lock) {
            if (address === camera) cameraServed = false else soundServed = false
            val portStays = cameraServed || soundServed
            current = if (portStays) null else listener.also { listener = null }
            open = clients.filter { !portStays || it.address === address }
        }
        current?.close()
        open.forEach { it.close() }
        if (joinMs > 0) current?.let { runCatching { it.thread.join(joinMs) } }
    }

    override fun stop() {
        synchronized(lock) { stopped = true; soundServed = false }
        stopServing(camera, joinMs = JOIN_MS)
        camera.refreshAudio()
        soundOnly.refreshAudio()
    }

    override fun facts(): StreamTransportFacts = synchronized(lock) {
        StreamTransportFacts(port = listener?.current.takeIf { cameraServed }, clients = clients.count { it.address === camera && it.attached })
    }

    private inner class Listener {
        /** Open once the acceptor thread's first bind has an answer. */
        val settled = CountDownLatch(1)
        private val closing = CountDownLatch(1)
        val thread = Thread(::run, "camera-rtsp-accept").apply { isDaemon = true }
        private var socket: ServerSocket? = null

        /** The bound port right now, without waiting; null while binding or waiting to try again. */
        @Volatile var current: Int? = null
            private set

        private fun run() {
            val server = bind() ?: return
            val closedEarly = synchronized(lock) {
                if (listener !== this) true else { socket = server; current = server.localPort; false }
            }
            settled.countDown()
            if (closedEarly) runCatching { server.close() } else acceptLoop(this, server)
        }

        /** Another app may hold the port for a while: try again until it is free, or null once closed. */
        private fun bind(): ServerSocket? {
            var refusals = 0
            while (true) {
                val server = openSocket()
                try {
                    server.reuseAddress = true
                    server.bind(InetSocketAddress(this@CameraRtspServer.port))
                    return server
                } catch (e: IOException) {
                    // A socket that failed to bind is still an open file.
                    runCatching { server.close() }
                    if (refusals == 0) log("rtsp listener could not bind port $port, retrying: ${e.javaClass.simpleName}")
                }
                settled.countDown()
                if (closing.await(minOf(60, 1L shl minOf(refusals++, 6)), TimeUnit.SECONDS)) return null
            }
        }

        fun close() {
            val s = synchronized(lock) { socket }
            s?.let { runCatching { it.close() } }
            closing.countDown()
            settled.countDown()
        }
    }

    override fun onParameterSets(sets: ParameterSets, attempt: Long) {
        advertised.set(Advertised(sets, attempt))
        camera.refreshAudio()
    }

    override fun onAccessUnit(nals: List<ByteArray>, keyFrame: Boolean, ptsUs: Long, attempt: Long) {
        // The camera checked this unit's attempt and then let go of its lock, so a newer attempt may
        // have published since: only the attempt whose sets are advertised reaches a client.
        val current = advertised.get()?.takeIf { it.attempt == attempt } ?: return
        val wire = accessUnitForTransport(nals, current.sets)
        if (wire.isEmpty()) return
        val timestamp = RtpH264Packetizer.rtpTimestamp(ptsUs)
        lastRtpTimestamp = timestamp
        val playing = synchronized(lock) { clients.filter { it.playing && it.session.rtpChannel != null } }
        playing.forEach { it.send(wire, timestamp, ptsUs) }
    }

    override fun onEncoderStopped(attempt: Long) {
        // A bounded reopen: the clients keep their place and receive fresh parameter sets with the next
        // IDR. Until then nothing is advertised: a DESCRIBE in the gap is refused rather than answered
        // with the previous encoder's sets. Only [attempt]'s own sets are retracted: a newer encoder
        // may have published between the camera deciding to retract and this call.
        advertised.updateAndGet { current -> current?.takeUnless { it.attempt == attempt } }
        // The owner may remove its indication during a bounded camera reopen. No microphone
        // capture crosses that gap; fresh video sets restart audio only after indication returns.
        camera.refreshAudio()
    }

    override fun onStreamEnded(through: Long) {
        // Chosen under the lock that adopts a client's lease, so the choice is exact: a client granted
        // by a newer session is not this ending's to drop, and one still inside its DESCRIBE is decided
        // by the answer it gets. Everything else goes, as it always has.
        val ended = synchronized(lock) { clients.filter { it.address === camera && it.endsWith(through) } }
        ended.forEach { it.close() }
    }

    private fun acceptLoop(owner: Listener, socket: ServerSocket) {
        var failing = false
        while (!socket.isClosed) {
            val accepted = try {
                socket.accept().also { failing = false }
            } catch (e: IOException) {
                if (socket.isClosed) break
                // The listening socket is still good after a failure such as too many open files.
                if (!failing) log("rtsp accept failed, retrying: ${e.javaClass.simpleName}")
                failing = true
                Thread.sleep(ACCEPT_RETRY_MS)
                continue
            }
            // The admission boundary: a connection beyond the bound is closed here, before it owns a
            // reader, a writer or a queue — so idle or half-open peers cannot multiply threads, and the
            // attached-stream limit further down bounds only what reaches the camera.
            val client = synchronized(lock) {
                if (listener !== owner || clients.size >= maxConnections) null
                else Client(accepted, nextClientId++).also { clients += it }
            }
            if (client == null) {
                runCatching { accepted.close() }
                continue
            }
            client.start()
        }
    }

    private fun sessionId(): String = RtspSession.sessionIdFrom(random.nextInt())

    /** One connection: its RTSP session, its lease on the camera, and its two threads. */
    private inner class Client(private val socket: Socket, id: Int) : StreamDescriber {
        val host: java.net.InetAddress = socket.inetAddress
        val session = RtspSession(sessionId(), this) {
            listOfNotNull(RtspSession.MOUNT_PATH, RtspSession.SOUND_PATH.takeIf { soundServed })
        }
        /** The camera's until this client names the other one. */
        val address: Address get() = if (session.mountPath == RtspSession.SOUND_PATH) soundOnly else camera
        private val packetizer = RtpH264Packetizer(ssrc = random.nextInt(), firstSequence = random.nextInt(0x10000))
        // Read once this client has been described its sound, so never before it has named its address.
        private val audioFormat by lazy { address.audio?.format ?: RtpAudio.AAC }
        private val audioPacketizer by lazy { audioFormat.packetizer(random.nextInt(), random.nextInt(0x10000)) }
        private val videoRtcp = RtcpSender(packetizer.ssrc)
        private val audioRtcp by lazy { RtcpSender(audioPacketizer.ssrc) }
        private val queue = LinkedBlockingQueue<ByteArray>()
        /** Set from the stream's bitrate when the camera grants it. */
        @Volatile private var queueLimit = queuePackets
        private val reader = Thread(::readLoop, "camera-rtsp-client-$id").apply { isDaemon = true }
        private val writer = Thread(::writeLoop, "camera-rtsp-send-$id").apply { isDaemon = true }
        private var lease: AutoCloseable? = null
        private var params: StreamParams? = null
        private var closed = false
        /** The camera session generation that granted [lease]; null while the client holds none. */
        private var grantedIn: Long? = null
        /**
         * True from the capacity check until the camera's answer is adopted or refused, and cleared in the
         * critical section that decides that answer: from then on the client is judged by its grant, so a
         * stream end that arrives before the DESCRIBE returns cannot be recorded and then forgotten.
         */
        private var describing = false
        /**
         * The latest stream end that arrived while this client was describing. Whose client it is cannot
         * be known until the camera answers, so the end is kept and applied to the answer: a grant at or
         * before it, or a refusal, is the ended session's and drops the client as the end always has.
         */
        private var endedWhileDescribing: Long? = null

        /**
         * Under [lock]: whether a stream end through generation [through] drops this client now. A client
         * still describing is decided when its answer arrives, so the end is recorded for it instead.
         */
        fun endsWith(through: Long): Boolean {
            if (describing) {
                endedWhileDescribing = maxOf(endedWhileDescribing ?: through, through)
                return false
            }
            return grantedIn.let { it == null || it <= through }
        }

        /**
         * Under [lock]: the camera has answered; stop recording ends and hand back the latest one recorded.
         * From here the client counts by its lease alone, so one just admitted never takes two places.
         */
        private fun answeredLocked(): Long? {
            describing = false
            address.attaching--
            return endedWhileDescribing.also { endedWhileDescribing = null }
        }

        @Volatile var playing = false
            private set

        val attached: Boolean get() = synchronized(lock) { lease != null }

        /** Under [lock]: attached to sound without a picture, which waits for none. */
        val pictureless: Boolean get() = lease != null && params == null

        fun start() {
            runCatching {
                socket.soTimeout = readTimeoutMs
                socket.tcpNoDelay = true
            }
            // The writer exists before the reader can finish a request: a graceful end waits for the
            // writer to drain the final response, and a join on a thread that has not started yet
            // returns at once, closing the socket with that response still queued.
            writer.start()
            reader.start()
        }

        override fun describe(request: StreamRequest, talkBack: Boolean): Described {
            val offered = talkBack && this@CameraRtspServer.talkBack != null
            val (attached, bound) = synchronized(lock) { (lease != null) to params }
            if (attached) return sdpOrRefusal(bound, offered)
            val full = synchronized(lock) {
                if (clients.count { it.address === address && it.attached } + address.attaching >= maxClients) true
                else { address.attaching++; describing = true; false }
            }
            if (full) return Described.Refused(CameraRefusal.BUSY)
            try {
                return when (val admission = address.source().acquireStream(request)) {
                    is StreamAdmission.Refused -> {
                        if (synchronized(lock) { answeredLocked() } != null) close()
                        Described.Refused(admission.reason)
                    }
                    is StreamAdmission.Granted -> {
                        val adopted = synchronized(lock) {
                            val ended = answeredLocked()
                            if (closed || (address === soundOnly && !soundServed) || (ended != null && admission.session <= ended)) {
                                false
                            } else {
                                lease = admission.lease
                                params = admission.params
                                admission.params?.let { queueLimit = maxOf(queuePackets, packetsQueuedAt(it.kbps)) }
                                grantedIn = admission.session
                                true
                            }
                        }
                        if (!adopted) {
                            runCatching { admission.lease.close() }
                            close()
                            Described.Refused(CameraRefusal.STOPPING)
                        } else {
                            afterAdoption()
                            sdpOrRefusal(admission.params, offered)
                        }
                    }
                }
            } finally {
                // Still describing only when the camera threw instead of answering.
                synchronized(lock) { if (describing) answeredLocked() }
            }
        }

        /**
         * Describe the RUNNING encoder's parameter sets, never a retained pair: the camera publishes a
         * new encoder's sets here before it wakes anyone, and clears them when the encoder stops, so a
         * DESCRIBE that finds none is one that arrived while no encoder runs and is refused instead.
         */
        private fun sdpOrRefusal(params: StreamParams?, talkBack: Boolean): Described {
            val sound = address.audio?.takeIf { it.available() }?.format
            if (params == null) return Described.Ready(Sdp.sound(session.id, sound, talkBack))
            val current = advertised.get()?.sets ?: return Described.Refused(CameraRefusal.STARVED)
            return Described.Ready(Sdp.video(session.id, current, params.fps, params.width, params.height, sound, talkBack))
        }

        /** From the encoder's thread: packetise for this client and queue; overflow drops the client, never blocks. */
        fun send(wire: List<ByteArray>, rtpTimestamp: Long, ptsUs: Long) {
            val channel = session.rtpChannel ?: return
            for (packet in packetizer.packetize(wire, rtpTimestamp)) {
                videoRtcp.sent(packet)
                if (!offerOrDrop(RtspInterleaved.frame(channel, packet))) {
                    dropBehind()
                    return
                }
            }
            if (session.audioRtpChannel != null) session.videoRtcpChannel?.let { channelRtcp ->
                videoRtcp.report(rtpTimestamp, ptsUs, clockUs(), wallMs())?.let { enqueue(RtspInterleaved.frame(channelRtcp, it)) }
            }
        }

        fun sendAudio(unit: ByteArray, ptsUs: Long, epoch: Long) {
            val accepted = synchronized(lock) {
                if (closed || !playing || address.audioEpoch.get() != epoch) return
                val channel = session.audioRtpChannel ?: return
                val timestamp = audioFormat.rtpTimestamp(ptsUs)
                var fits = true
                for (packet in audioPacketizer.packetize(unit, timestamp)) {
                    audioRtcp.sent(packet)
                    if (!offerOrDrop(RtspInterleaved.frame(channel, packet))) { fits = false; break }
                }
                if (fits) session.audioRtcpChannel?.let { channelRtcp ->
                    audioRtcp.report(timestamp, ptsUs, clockUs(), wallMs())?.let {
                        fits = offerOrDrop(RtspInterleaved.frame(channelRtcp, it))
                    }
                }
                fits
            }
            // A close enters capture lifetime management, so never call it under the client lock.
            if (!accepted) dropBehind()
        }

        /** Never waits: a full queue means this client is behind, and the encoder's thread is not the one to pay for it. */
        private fun offerOrDrop(bytes: ByteArray): Boolean = queue.size < queueLimit && queue.offer(bytes)

        private fun readLoop() {
            // A protocol-level end (TEARDOWN, a malformed request) lets the writer deliver the final
            // response before the socket closes; a transport-level end closes at once.
            var graceful = false
            try {
                val input = BufferedInputStream(socket.getInputStream())
                while (true) {
                    val head = readRequestHead(input) ?: break
                    val request = RtspRequest.parse(head)
                    if (request == null) {
                        enqueue(RtspResponse(400, "Bad Request", listOf("Server" to RtspSession.SERVER_NAME)).encode())
                        graceful = true
                        break
                    }
                    val bodyLength = request.header("content-length")?.toIntOrNull() ?: 0
                    if (bodyLength < 0 || bodyLength > maxBodyBytes) {
                        // Part of the admission boundary: a body beyond the bound is never read or held.
                        enqueue(RtspResponse(413, "Request Entity Too Large", listOf("CSeq" to (request.cseq?.toString() ?: "0"), "Server" to RtspSession.SERVER_NAME)).encode())
                        graceful = true
                        break
                    }
                    if (bodyLength > 0) skip(input, bodyLength)
                    val outcome = session.handle(request, packetizer.nextSequence, lastRtpTimestamp)
                    if (outcome.stopPlaying) {
                        playing = false
                        stopTalking()
                        address.refreshAudio()
                    }
                    // The 200 PLAY is queued BEFORE media delivery is enabled, so on the one ordered
                    // byte stream the response always precedes the first interleaved frame; the sync
                    // frame is requested right after so the picture the client needs is on its way.
                    enqueue(outcome.response.encode())
                    if (outcome.startPlaying) {
                        playing = true
                        if (session.rtpChannel != null) address.source().requestKeyFrame()
                        address.refreshAudio()
                    }
                    if (outcome.close) {
                        graceful = true
                        break
                    }
                }
            } catch (_: IOException) {
                // Timeout, reset or our own close: every one of these ends the client the same way.
            } finally {
                // Let the writer drain the final response, but only for a bounded time: a peer that
                // sends TEARDOWN and then stops reading must not keep the lease through a stalled write.
                if (graceful && queue.offer(POISON)) runCatching { writer.join(DRAIN_MS) }
                close()
            }
        }

        private fun writeLoop() {
            try {
                val output = socket.getOutputStream()
                while (true) {
                    val bytes = queue.take()
                    if (bytes === POISON) break
                    output.write(bytes)
                }
                output.flush()
            } catch (_: IOException) {
                // The socket is gone; close() below settles everything else.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                close()
            }
        }

        private fun enqueue(bytes: ByteArray) {
            if (!offerOrDrop(bytes)) dropBehind()
        }

        /** Picture, sound and response threads can each find the queue full; only the one that closes the client logs. */
        private fun dropBehind() {
            if (close()) log("rtsp client dropped: it cannot keep up with the stream")
        }

        /** Idempotent; safe from any thread, including the encoder's. True for the call that closed the client. */
        fun close(): Boolean {
            val toRelease: AutoCloseable?
            synchronized(lock) {
                if (closed) return false
                closed = true
                playing = false
                toRelease = lease
                lease = null
                params = null
                grantedIn = null
                clients.remove(this)
            }
            stopTalking()
            runCatching { socket.close() }
            queue.clear()
            queue.offer(POISON)
            address.refreshAudio()
            toRelease?.let { runCatching { it.close() } }
            return true
        }

        private fun stopTalking() {
            if (callers.gone(this)) talkBack?.stop()
        }

        /**
         * The next request's header block, or null at end of stream. Of the interleaved frames that come
         * between requests, those on the talk-back track are the client's voice; any other (RTCP receiver
         * reports) is consumed and ignored, as RFC 2326 allows.
         */
        private fun readRequestHead(input: InputStream): String? {
            while (true) {
                input.mark(1)
                val first = input.read()
                if (first < 0) return null
                if (first == RtspInterleaved.MAGIC.toInt()) {
                    val channel = input.read()
                    val hi = input.read()
                    val lo = input.read()
                    if (hi < 0 || lo < 0) return null
                    val size = (hi shl 8) or lo
                    if (playing && channel == session.talkRtpChannel) {
                        val packet = ByteArray(size)
                        java.io.DataInputStream(input).readFully(packet)
                        MuLaw.payload(packet)?.let { if (callers.plays(MuLaw.source(packet), this)) talkBack?.play(it) }
                    } else skip(input, size)
                    continue
                }
                input.reset()
                val head = ByteArrayOutputStream()
                var matched = 0
                while (matched < 4) {
                    val b = input.read()
                    if (b < 0) return null
                    head.write(b)
                    if (head.size() > MAX_HEAD_BYTES) throw IOException("request too large")
                    matched = when {
                        b == '\r'.code && (matched == 0 || matched == 2) -> matched + 1
                        b == '\n'.code && (matched == 1 || matched == 3) -> matched + 1
                        b == '\r'.code -> 1
                        else -> 0
                    }
                }
                return head.toString(Charsets.US_ASCII.name())
            }
        }

        private fun skip(input: InputStream, count: Int) {
            var remaining = count
            while (remaining > 0) {
                val skipped = input.skip(remaining.toLong())
                if (skipped <= 0) {
                    if (input.read() < 0) throw IOException("eof in body")
                    remaining--
                } else {
                    remaining -= skipped.toInt()
                }
            }
        }
    }

    companion object {
        const val DEFAULT_PORT = 8554
        /** At each address. */
        const val MAX_CLIENTS = 4
        /** Attached streams plus a little room for a client that is still describing or tearing down. */
        const val MAX_CONNECTIONS = 12
        /** RTSP request bodies here are keepalive or parameter probes; anything larger is not a client we serve. */
        const val MAX_BODY_BYTES = 16 * 1024
        /** The least a client may have queued, whatever the bitrate. */
        const val QUEUE_PACKETS = 512
        /**
         * Two seconds of a [kbps] stream; beyond it the client is not keeping up. A stream opens with one or two
         * whole pictures, each up to about 0.8 s of its bitrate and queued within milliseconds, so less than that
         * drops a client that has had no time to read.
         */
        private fun packetsQueuedAt(kbps: Int): Int = kbps * 2 * 1_000 / 8 / RtpH264Packetizer.DEFAULT_MAX_PAYLOAD
        /** One and a half times the advertised session timeout: a peer that sends nothing for this long is gone. */
        const val READ_TIMEOUT_MS = RtspSession.SESSION_TIMEOUT_S * 1_500
        private const val JOIN_MS = 2_000L
        /** Shorter than [JOIN_MS], so a stop never outwaits it. */
        private const val ACCEPT_RETRY_MS = 500L
        private const val BIND_WAIT_MS = 2_000L
        private const val DRAIN_MS = 2_000L
        private const val MAX_HEAD_BYTES = 16 * 1024
        private val POISON = ByteArray(0)
    }
}
