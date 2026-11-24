package io.panelassistant.android.media

import io.panelassistant.android.CommandOrigin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal interface AudioPlaybackRun {
    suspend fun execute()
    fun cancel()
}

internal fun interface AudioPlaybackRunFactory {
    fun create(url: String): AudioPlaybackRun
    fun createSpeech(url: String): AudioPlaybackRun = create(url)

    fun createAuthorized(url: String, origin: CommandOrigin): AudioPlaybackRun =
        throw UnsupportedOperationException("this panel has no command audio")

    fun createNotification(url: String?, route: NotificationAudioRoute, canStart: () -> Boolean): AudioPlaybackRun =
        throw UnsupportedOperationException("this panel has no notification audio")

    /** Speech Panel Assistant streams as [streamId]: held until that stream's end. */
    fun createStream(streamId: String): AudioPlaybackRun =
        throw UnsupportedOperationException("this panel has no voice stream")

    /** Stop a queued stream that will never acquire the playback lane. */
    fun retireStream(streamId: String) = Unit

    /** Wait for asynchronously stopped stream audio to release the speaker. */
    suspend fun awaitRetiredOutput() = Unit

    /** How stream [streamId] ended, once it has. */
    fun streamEnded(streamId: String): VoiceStreamEnd? = null
}

/** Owns one latest-wins announcement lane for the service lifetime. */
internal class AudioPlaybackCoordinator(
    private val factory: AudioPlaybackRunFactory,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onFailure: (Throwable) -> Unit = {},
    /**
     * The lane started (true) or stopped (false) being busy: a request queued, playing or releasing audio. Called under
     * this coordinator's monitor, so it must only hand the change on.
     */
    private val onBusyChanged: (Boolean) -> Unit = {},
    private val notificationRoute: (critical: Boolean) -> NotificationAudioRoute? = { null },
    private val alarmPlaybackAllowed: () -> Boolean = { notificationRoute(true) == NotificationAudioRoute.ALARM },
) {
    enum class State { IDLE, QUEUED, ACTIVE, FAILED, CLOSED }

    enum class Outcome { PLAYED, STOPPED, SUPERSEDED, FAILED }

    data class Completion(val outcome: Outcome, val error: String? = null)

    data class Playback(val generation: Long, val completion: Deferred<Completion>)

    data class Snapshot(
        val state: State,
        val generation: Long,
        val error: String? = null,
    ) {
        fun statusText(): String = when (state) {
            State.IDLE -> "idle"
            State.QUEUED -> "queued"
            State.ACTIVE -> "active"
            State.FAILED -> "failed" + error?.let { " · $it" }.orEmpty()
            State.CLOSED -> "closed"
        }
    }

    private data class Request(
        val generation: Long,
        val url: String,
        val speech: Boolean,
        val stream: String? = null,
        val notification: Notification? = null,
        val completion: CompletableDeferred<Completion>? = null,
        val origin: CommandOrigin? = null,
    )

    private data class Notification(
        val owner: Any,
        val url: String?,
        val critical: Boolean,
        val fresh: () -> Boolean,
        val eligible: () -> Boolean,
    )

    private class Active(
        val request: Request,
        val job: Job,
        private val cancelPlayback: () -> Unit,
    ) {
        // Accessed under the coordinator's monitor. Resolve the caller only when the job has released output.
        var completion: Completion? = null
        val generation get() = request.generation

        fun cancel(reason: Completion) {
            val previous = completion
            if (previous?.outcome == Outcome.SUPERSEDED && reason.outcome == Outcome.STOPPED) completion = reason
            if (previous != null) return
            completion = reason
            cancelPlayback()
            job.cancel()
        }
    }

    private val owner = SupervisorJob()
    private val scope = CoroutineScope(owner + dispatcher)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var generation = 0L
    private var queued: Request? = null
    // Until revalidated, a notification leaves the queued or playing announcement untouched.
    private var pendingNotification: Request? = null
        set(value) {
            field = value
            updateBusy()
        }
    private var closed = false
    private var busy = false
    // Keep the hold during an asynchronous native retirement, even after the UI reports Stop.
    private var streamRetirement: Any? = null
    private var snapshot = Snapshot(State.IDLE, 0L)
        set(next) {
            field = next
            updateBusy()
        }

    private fun updateBusy() {
        val next = streamRetirement != null || pendingNotification != null || active != null ||
            snapshot.state == State.QUEUED || snapshot.state == State.ACTIVE
        if (next == busy) return
        busy = next
        runCatching { onBusyChanged(next) }
    }

    private var active: Active? = null
    private val worker = scope.launch { consume() }

    /** Accept an announcement for this service lifetime. A newer accepted request replaces older work. */
    @Synchronized
    fun submit(url: String, origin: CommandOrigin? = null): Boolean =
        admit(url, false, null, origin = origin) != null

    /**
     * As [submit], but returns the generation the accepted announcement was given, or null when
     * admission is closed. A caller that must watch its own announcement has to learn the generation
     * in the same critical section that assigned it: reading [snapshot] afterwards can return a
     * later announcement's generation and leave the caller watching work that is not its own.
     */
    @Synchronized
    fun submitForGeneration(url: String, speech: Boolean = false): Long? = admit(url, speech, null)?.generation

    /**
     * As [submitForGeneration], for speech Panel Assistant streams as [streamId]: the run holds the lane, and
     * so the panel's media, until Panel Assistant ends that stream. A newer request replaces it, and
     * cancelling it stops the stream on this panel.
     */
    @Synchronized
    fun submitStreamForGeneration(streamId: String): Long? = admit("", true, streamId)?.generation

    /** Assist waits for this request's own result, even if newer audio changes the visible snapshot. */
    @Synchronized
    fun submitTrackedSpeech(url: String, streamId: String? = null): Playback? {
        val completion = CompletableDeferred<Completion>()
        val request = admit(url, true, streamId, completion = completion) ?: return null
        return Playback(request.generation, completion)
    }

    /** Withdraw a server stream even if its announcement has yet to enter the playback lane. */
    fun retireStream(streamId: String) = factory.retireStream(streamId)

    /** A notification must be fresh at start and remain eligible throughout playback. */
    @Synchronized
    fun submitNotification(
        owner: Any,
        url: String?,
        critical: Boolean,
        fresh: () -> Boolean = { true },
        eligible: () -> Boolean,
    ): Long? {
        val notification = Notification(owner, url, critical, fresh, eligible)
        if (closed || routeForStart(notification) == null) return null
        return admit("", false, null, notification)?.generation
    }

    /** How stream [streamId] ended, once it has. */
    fun streamEnded(streamId: String): VoiceStreamEnd? = factory.streamEnded(streamId)

    private fun admit(
        url: String,
        speech: Boolean,
        stream: String?,
        notification: Notification? = null,
        completion: CompletableDeferred<Completion>? = null,
        origin: CommandOrigin? = null,
    ): Request? {
        if (closed) return null
        val request = Request(++generation, url, speech, stream, notification, completion, origin)
        if (notification == null) {
            replaceQueued(request)
            snapshot = Snapshot(State.QUEUED, request.generation)
            pendingNotification = null
        } else {
            if (snapshot.state != State.ACTIVE && queued == null) {
                snapshot = Snapshot(State.QUEUED, request.generation)
            }
            pendingNotification = request
        }
        if (wake.trySend(Unit).isSuccess) return request
        closeAdmission()
        return null
    }

    /** Close admission immediately so an HTTP request cannot receive a false acceptance during teardown. */
    @Synchronized
    fun closeAdmission() {
        if (closed) return
        closed = true
        replaceQueued(null, CLOSED)
        pendingNotification = null
        snapshot = Snapshot(State.CLOSED, generation)
        wake.close()
    }

    /** Trigger current resource cancellation without waiting; used from the Android main thread before teardown blocks it. */
    @Synchronized
    fun cancelCurrent() {
        active?.cancel(INTERRUPTED)
    }

    /** Stop everything already admitted by the announcement lane without closing future admission. */
    @Synchronized
    fun stopAnnouncements() {
        val stopped = snapshot.takeIf { it.state == State.QUEUED || it.state == State.ACTIVE }
        replaceQueued(null, STOPPED)
        pendingNotification = null
        if (stopped != null) snapshot = Snapshot(State.IDLE, stopped.generation)
        active?.cancel(STOPPED)
    }

    /** Cancel only the queued or active announcement that was assigned [expectedGeneration]. */
    @Synchronized
    fun cancelGeneration(expectedGeneration: Long): Boolean {
        if (pendingNotification?.generation == expectedGeneration) {
            complete(expectedGeneration)
            return true
        }
        if (snapshot.generation != expectedGeneration) return false
        return when (snapshot.state) {
            State.QUEUED -> {
                complete(expectedGeneration, STOPPED)
                true
            }
            State.ACTIVE -> {
                val current = active?.takeIf { it.generation == expectedGeneration } ?: return false
                snapshot = Snapshot(State.IDLE, expectedGeneration)
                current.cancel(STOPPED)
                true
            }
            State.IDLE, State.FAILED, State.CLOSED -> false
        }
    }

    /** Release a retired session's queued and active notification audio by identity. */
    @Synchronized
    fun cancelNotifications(owner: Any) {
        pendingNotification?.takeIf { it.notification?.owner === owner }?.let { complete(it.generation) }
        queued?.takeIf { it.notification?.owner === owner }?.let { complete(it.generation) }
        val playing = active?.takeIf { it.request.notification?.owner === owner } ?: return
        playing.cancel(INTERRUPTED)
        complete(playing.generation)
    }

    /** Cancel the current run and wait up to [timeoutMs] for its owned resources to finish cleanup. */
    suspend fun close(timeoutMs: Long): Boolean {
        require(timeoutMs > 0L)
        closeAdmission()
        cancelCurrent()
        owner.cancel()
        return withTimeoutOrNull(timeoutMs) {
            owner.join()
            true
        } ?: false
    }

    @Synchronized
    fun snapshot(): Snapshot = snapshot

    private suspend fun consume() {
        try {
            while (wake.receiveCatching().isSuccess) {
                synchronized(this) { queued }?.let(::discardRevoked)
                val request = if (hasQualifiedRequest()) {
                    val previous = synchronized(this) { active?.also { it.cancel(SUPERSEDED) } }
                    if (previous != null) {
                        previous.job.cancelAndJoin()
                        clearActive(previous)
                    }
                    selectRequest()
                } else {
                    null
                }
                awaitStreamRetirement()
                if (request == null || discardRevoked(request) || !stillQueued(request.generation)) continue
                val notification = request.notification
                val origin = request.origin
                var playbackAllowed: (() -> Boolean)? = null
                val run = try {
                    when {
                        notification != null -> {
                            val route = routeForStart(notification)
                            if (route == null) {
                                complete(request.generation)
                                continue
                            }
                            playbackAllowed = {
                                notification.eligible() && when (route) {
                                    NotificationAudioRoute.MEDIA -> notificationRoute(notification.critical) != null
                                    NotificationAudioRoute.ALARM -> alarmPlaybackAllowed()
                                }
                            }
                            factory.createNotification(notification.url, route) {
                                val currentRoute = routeForStart(notification)
                                currentRoute != null &&
                                    (route == NotificationAudioRoute.MEDIA || route == currentRoute)
                            }
                        }
                        request.stream != null -> factory.createStream(request.stream)
                        request.speech -> factory.createSpeech(request.url)
                        origin != null -> factory.createAuthorized(request.url, origin)
                        else -> factory.create(request.url)
                    }
                } catch (error: Throwable) {
                    fail(request.generation, error)
                    continue
                }
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val policy = playbackAllowed
                        if (policy == null) run.execute() else executeNotification(run, policy)
                        ensureActive()
                        complete(request.generation)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Throwable) {
                        fail(request.generation, error)
                    }
                }
                val current = Active(request, job) {
                    request.stream?.let(::retireLaneStream)
                    run.cancel()
                }
                if (!publishActive(request.generation, current)) {
                    // A displaced queued stream was already retired in replaceQueued().
                    run.cancel()
                    job.cancel()
                    if (isClosed()) break else continue
                }
                job.invokeOnCompletion {
                    clearActive(current)
                }
                job.start()
            }
        } finally {
            withContext(NonCancellable) {
                val current = synchronized(this@AudioPlaybackCoordinator) { active?.also { it.cancel(CLOSED) } }
                current?.job?.cancelAndJoin()
                awaitStreamRetirement()
            }
        }
    }

    private fun discardRevoked(request: Request): Boolean {
        // Checking REST authority can enter the configuration lock that the HTTP admission already holds.
        if (request.origin?.admitsExecution() != false) return false
        synchronized(this) {
            if (queued === request) {
                replaceQueued(null, STOPPED)
                if (snapshot.generation == request.generation) {
                    val playing = active?.takeIf { it.completion == null }
                    snapshot = if (playing == null) Snapshot(State.IDLE, request.generation)
                    else Snapshot(State.ACTIVE, playing.generation)
                }
            }
        }
        return true
    }

    private fun routeForStart(notification: Notification): NotificationAudioRoute? {
        if (!notification.eligible()) return null
        return notificationRoute(notification.critical)?.takeIf { notification.fresh() }
    }

    private suspend fun executeNotification(run: AudioPlaybackRun, playbackAllowed: () -> Boolean) = coroutineScope {
        val playback = launch { run.execute() }
        val monitor = launch {
            while (true) {
                delay(NOTIFICATION_POLICY_POLL_MS)
                if (!playbackAllowed()) {
                    run.cancel()
                    playback.cancel()
                    break
                }
            }
        }
        try {
            playback.join()
        } finally {
            monitor.cancel()
        }
    }

    /** Do not cancel a playing announcement for a queued notification that was since suppressed. */
    @Synchronized
    private fun hasQualifiedRequest(): Boolean =
        !closed && (queued != null || qualifiedNotification() != null)

    @Synchronized
    private fun selectRequest(): Request? {
        if (closed) return null
        qualifiedNotification()?.let { notification ->
            replaceQueued(notification)
            snapshot = Snapshot(State.QUEUED, notification.generation)
            pendingNotification = null
        }
        return queued
    }

    /** Retire the displaced stream's wire traffic, and settle its waiter before it can start. */
    private fun replaceQueued(request: Request?, outcome: Completion = SUPERSEDED) {
        val displaced = queued
        queued = request
        val displacedStream = displaced?.stream
        if (displacedStream != null && displacedStream != request?.stream) retireLaneStream(displacedStream)
        displaced?.completion?.complete(outcome)
    }

    @Synchronized
    private fun retireLaneStream(streamId: String) {
        retireStream(streamId)
        streamRetirement = Any()
        updateBusy()
        wake.trySend(Unit)
    }

    private suspend fun awaitStreamRetirement() {
        while (true) {
            val retirement = synchronized(this) { streamRetirement } ?: return
            factory.awaitRetiredOutput()
            synchronized(this) {
                if (streamRetirement === retirement) {
                    streamRetirement = null
                    updateBusy()
                    return
                }
            }
        }
    }

    private fun qualifiedNotification(): Request? {
        val request = pendingNotification ?: return null
        if (routeForStart(checkNotNull(request.notification)) != null) return request
        complete(request.generation)
        return null
    }

    @Synchronized
    private fun isClosed(): Boolean = closed

    @Synchronized
    private fun stillQueued(requestGeneration: Long): Boolean =
        !closed && snapshot.generation == requestGeneration && snapshot.state == State.QUEUED &&
            pendingNotification == null && streamRetirement == null

    @Synchronized
    private fun publishActive(requestGeneration: Long, current: Active): Boolean {
        if (!stillQueued(requestGeneration)) return false
        active = current
        snapshot = Snapshot(State.ACTIVE, requestGeneration)
        if (queued?.generation == requestGeneration) queued = null
        return true
    }

    @Synchronized
    private fun clearActive(expected: Active) {
        if (active !== expected) return
        active = null
        val completion = expected.completion?.takeUnless {
            it.outcome == Outcome.SUPERSEDED && !hasQualifiedRequest()
        } ?: INTERRUPTED
        // A pending replacement can disappear while output from the interrupted request releases.
        if (snapshot.generation == expected.generation && snapshot.state == State.ACTIVE) {
            snapshot = Snapshot(State.FAILED, expected.generation, completion.error ?: INTERRUPTED.error)
        }
        updateBusy()
        expected.request.completion?.complete(completion)
    }

    @Synchronized
    private fun complete(requestGeneration: Long, completion: Completion = PLAYED) {
        if (queued?.generation == requestGeneration) replaceQueued(null, completion)
        val playing = active?.takeIf { it.generation == requestGeneration }
        if (playing?.completion == null) playing?.completion = completion
        if (!closed && snapshot.generation == requestGeneration) {
            snapshot = Snapshot(State.IDLE, requestGeneration)
        }
        if (pendingNotification?.generation == requestGeneration) pendingNotification = null
    }

    private fun fail(requestGeneration: Long, error: Throwable) {
        runCatching { onFailure(error) }
        val detail = error.javaClass.simpleName.takeIf { it.isNotBlank() }?.take(MAX_ERROR_CHARS) ?: "error"
        val completion = Completion(Outcome.FAILED, detail)
        synchronized(this) {
            if (queued?.generation == requestGeneration) replaceQueued(null, completion)
            val playing = active?.takeIf { it.generation == requestGeneration }
            if (playing?.completion == null) playing?.completion = completion
            if (snapshot.generation == requestGeneration &&
                (snapshot.state == State.QUEUED || snapshot.state == State.ACTIVE)
            ) {
                snapshot = Snapshot(State.FAILED, requestGeneration, detail)
            }
        }
    }

    private companion object {
        val PLAYED = Completion(Outcome.PLAYED)
        val STOPPED = Completion(Outcome.STOPPED)
        val SUPERSEDED = Completion(Outcome.SUPERSEDED)
        val INTERRUPTED = Completion(Outcome.FAILED, "Playback was interrupted")
        val CLOSED = Completion(Outcome.FAILED, "The announcement coordinator closed while the reply was playing")
        const val MAX_ERROR_CHARS = 160
        const val NOTIFICATION_POLICY_POLL_MS = 250L
    }
}
