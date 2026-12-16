package io.panelassistant.android.media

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

    /** A timer's sound, played like speech but never adapted to the room's noise. */
    fun createChime(url: String): AudioPlaybackRun = createSpeech(url)

    fun createNotification(url: String?, route: NotificationAudioRoute, canStart: () -> Boolean): AudioPlaybackRun =
        throw UnsupportedOperationException("this panel has no notification audio")

    /** Speech Panel Assistant streams as [streamId]: held until that stream's end. */
    /** As [createStream], for a streamed chime (a timer), which keeps the panel volume. */
    fun createStreamChime(streamId: String): AudioPlaybackRun = createStream(streamId)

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
        val adaptive: Boolean = speech,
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
    private val pendingBusy = ArrayDeque<Boolean>()
    private var busyDraining = false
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
        pendingBusy.addLast(next)
    }

    private fun drainBusy() {
        if (Thread.holdsLock(this)) return
        while (true) {
            val next = synchronized(this) {
                if (busyDraining || pendingBusy.isEmpty()) return
                busyDraining = true
                pendingBusy.removeFirst()
            }
            try {
                runCatching { onBusyChanged(next) }
            } finally {
                val more = synchronized(this) {
                    busyDraining = false
                    pendingBusy.isNotEmpty()
                }
                if (!more) return
            }
        }
    }

    private inline fun <T> withLock(block: () -> T): T {
        val result = synchronized(this, block)
        drainBusy()
        return result
    }

    private var active: Active? = null
    private val worker = scope.launch { consume() }

    /** Accept an announcement for this service lifetime. A newer accepted request replaces older work. */
    fun submit(url: String): Boolean = submitForGeneration(url) != null

    /**
     * As [submit], but returns the generation the accepted announcement was given, or null when
     * admission is closed. A caller that must watch its own announcement has to learn the generation
     * in the same critical section that assigned it: reading [snapshot] afterwards can return a
     * later announcement's generation and leave the caller watching work that is not its own.
     */
    fun submitForGeneration(url: String, speech: Boolean = false): Long? =
        withLock { admit(url, speech, null)?.generation }

    /**
     * As [submitForGeneration], for speech Panel Assistant streams as [streamId]: the run holds the lane, and
     * so the panel's media, until Panel Assistant ends that stream. A newer request replaces it, and
     * cancelling it stops the stream on this panel.
     */
    fun submitStreamForGeneration(streamId: String): Long? =
        withLock { admit("", true, streamId)?.generation }

    /** Assist waits for this request's own result, even if newer audio changes the visible snapshot. */
    fun submitTrackedSpeech(url: String, streamId: String? = null, adaptive: Boolean = true): Playback? = withLock {
        val completion = CompletableDeferred<Completion>()
        val request = admit(url, true, streamId, completion = completion, adaptive = adaptive) ?: return@withLock null
        Playback(request.generation, completion)
    }

    /** Withdraw a server stream even if its announcement has yet to enter the playback lane. */
    fun retireStream(streamId: String) = factory.retireStream(streamId)

    /** A notification must be fresh at start and remain eligible throughout playback. */
    fun submitNotification(
        owner: Any,
        url: String?,
        critical: Boolean,
        fresh: () -> Boolean = { true },
        eligible: () -> Boolean,
    ): Long? = withLock {
        val notification = Notification(owner, url, critical, fresh, eligible)
        if (closed || routeForStart(notification) == null) return@withLock null
        admit("", false, null, notification)?.generation
    }

    /** How stream [streamId] ended, once it has. */
    fun streamEnded(streamId: String): VoiceStreamEnd? = factory.streamEnded(streamId)

    private fun admit(
        url: String,
        speech: Boolean,
        stream: String?,
        notification: Notification? = null,
        completion: CompletableDeferred<Completion>? = null,
        adaptive: Boolean = speech,
    ): Request? {
        if (closed) return null
        val request = Request(++generation, url, speech, stream, notification, completion, adaptive)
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
    fun closeAdmission(): Unit = withLock {
        if (closed) return@withLock
        closed = true
        replaceQueued(null, CLOSED)
        pendingNotification = null
        snapshot = Snapshot(State.CLOSED, generation)
        wake.close()
    }

    /** Trigger current resource cancellation without waiting; used from the Android main thread before teardown blocks it. */
    fun cancelCurrent(): Unit = withLock {
        active?.cancel(INTERRUPTED)
    }

    /** Stop everything already admitted by the announcement lane without closing future admission. */
    fun stopAnnouncements(): Unit = withLock {
        val stopped = snapshot.takeIf { it.state == State.QUEUED || it.state == State.ACTIVE }
        replaceQueued(null, STOPPED)
        pendingNotification = null
        if (stopped != null) snapshot = Snapshot(State.IDLE, stopped.generation)
        active?.cancel(STOPPED)
    }

    /** Cancel only the queued or active announcement that was assigned [expectedGeneration]. */
    fun cancelGeneration(expectedGeneration: Long): Boolean = withLock {
        if (pendingNotification?.generation == expectedGeneration) {
            complete(expectedGeneration)
            return@withLock true
        }
        if (snapshot.generation != expectedGeneration) return@withLock false
        when (snapshot.state) {
            State.QUEUED -> {
                complete(expectedGeneration, STOPPED)
                true
            }
            State.ACTIVE -> {
                val current = active?.takeIf { it.generation == expectedGeneration } ?: return@withLock false
                snapshot = Snapshot(State.IDLE, expectedGeneration)
                current.cancel(STOPPED)
                true
            }
            State.IDLE, State.FAILED, State.CLOSED -> false
        }
    }

    /** Release a retired session's queued and active notification audio by identity. */
    fun cancelNotifications(owner: Any): Unit = withLock {
        pendingNotification?.takeIf { it.notification?.owner === owner }?.let { complete(it.generation) }
        queued?.takeIf { it.notification?.owner === owner }?.let { complete(it.generation) }
        val playing = active?.takeIf { it.request.notification?.owner === owner } ?: return@withLock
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
                if (request == null || !stillQueued(request.generation)) continue
                val notification = request.notification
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
                        request.stream != null ->
                            if (request.adaptive) factory.createStream(request.stream) else factory.createStreamChime(request.stream)
                        request.speech -> if (request.adaptive) factory.createSpeech(request.url) else factory.createChime(request.url)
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
    private fun hasQualifiedRequest(): Boolean = withLock {
        !closed && (queued != null || qualifiedNotification() != null)
    }

    private fun selectRequest(): Request? = withLock {
        if (closed) return@withLock null
        qualifiedNotification()?.let { notification ->
            replaceQueued(notification)
            snapshot = Snapshot(State.QUEUED, notification.generation)
            pendingNotification = null
        }
        queued
    }

    /** Retire the displaced stream's wire traffic, and settle its waiter before it can start. */
    private fun replaceQueued(request: Request?, outcome: Completion = SUPERSEDED) {
        val displaced = queued
        queued = request
        val displacedStream = displaced?.stream
        if (displacedStream != null && displacedStream != request?.stream) retireLaneStream(displacedStream)
        displaced?.completion?.complete(outcome)
    }

    private fun retireLaneStream(streamId: String) = withLock {
        retireStream(streamId)
        streamRetirement = Any()
        updateBusy()
        wake.trySend(Unit)
    }

    private suspend fun awaitStreamRetirement() {
        while (true) {
            val retirement = synchronized(this) { streamRetirement } ?: return
            factory.awaitRetiredOutput()
            val cleared = withLock {
                if (streamRetirement === retirement) {
                    streamRetirement = null
                    updateBusy()
                    true
                } else {
                    false
                }
            }
            if (cleared) return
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

    private fun publishActive(requestGeneration: Long, current: Active): Boolean = withLock {
        if (!stillQueued(requestGeneration)) return@withLock false
        active = current
        snapshot = Snapshot(State.ACTIVE, requestGeneration)
        if (queued?.generation == requestGeneration) queued = null
        true
    }

    private fun clearActive(expected: Active): Unit = withLock {
        if (active !== expected) return@withLock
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

    private fun complete(requestGeneration: Long, completion: Completion = PLAYED) = withLock {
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
        withLock {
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
