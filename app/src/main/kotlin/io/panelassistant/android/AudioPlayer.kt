package io.panelassistant.android

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import io.panelassistant.android.media.AudioPlaybackRun
import io.panelassistant.android.media.AudioPlaybackRunFactory
import io.panelassistant.android.media.MediaStream
import io.panelassistant.android.media.MediaStreamFactory
import io.panelassistant.android.media.NotificationAudioRoute
import io.panelassistant.android.util.BoundedStreams
import io.panelassistant.android.util.closeBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Builds one resource-owned URL download and speaker playback run per accepted announcement. */
object AudioPlayer {
    internal const val MAX_AUDIO_BYTES = 32L * 1024L * 1024L

    /** Larger media streams directly: fetching all of it first would delay its start. */
    internal const val MAX_SHORT_MEDIA_BYTES = 2L * 1024L * 1024L
    private const val SHORT_MEDIA_TIMEOUT_MS = 15_000L

    /** An NSPanel Pro decodes MP3 at about five times playing speed, so this is at most three seconds' wait. */
    private const val MAX_MEDIA_DECODE_US = 15_000_000L
    internal const val TEMP_PREFIX = "ha-paneld-audio-"
    internal const val TEMP_SUFFIX = ".media"

    internal fun factory(cacheDir: File, streams: io.panelassistant.android.media.VoiceStreamPlayback? = null): AudioPlaybackRunFactory {
        cleanupStale(cacheDir)
        return object : AudioPlaybackRunFactory {
            override fun create(url: String) = createRun(url, false)
            // Replies and announcements follow adaptive volume; a chime plays at the panel volume.
            override fun createSpeech(url: String) = createRun(url, true, clip = AndroidAudioClip(adaptive = true))
            override fun createChime(url: String) = createRun(url, true)
            override fun createStream(streamId: String): AudioPlaybackRun = stream(streamId, true)
            override fun createStreamChime(streamId: String): AudioPlaybackRun = stream(streamId, false)
            private fun stream(streamId: String, adaptive: Boolean): AudioPlaybackRun =
                io.panelassistant.android.media.StreamedSpeechRun(
                    streams ?: throw UnsupportedOperationException("this panel has no voice stream"),
                    streamId,
                    adaptive,
                )
            override fun streamEnded(streamId: String) = streams?.ended(streamId)
            override fun retireStream(streamId: String) { streams?.retire(streamId) }
            override suspend fun awaitRetiredOutput() { streams?.awaitRetiredOutput() }

            override fun createNotification(
                url: String?,
                route: NotificationAudioRoute,
                canStart: () -> Boolean,
            ): AudioPlaybackRun {
                val clip = AndroidAudioClip(
                    usage = if (route == NotificationAudioRoute.ALARM) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_MEDIA,
                    contentType = if (url == null) AudioAttributes.CONTENT_TYPE_SONIFICATION else AudioAttributes.CONTENT_TYPE_SPEECH,
                    canStart = canStart,
                )
                if (url != null) {
                    return createRun(
                        url, speech = true, clip = clip,
                        transfer = HttpAudioTransfer(MAX_AUDIO_BYTES, followRedirects = false),
                    )
                }
                return createRun("", speech = false, clip = clip, transfer = object : AudioTransfer {
                    override fun download(url: String, destination: File) = destination.writeBytes(NotificationChime.wav())
                    override fun cancel() = Unit
                    override fun close() = Unit
                })
            }

            private fun createRun(
                url: String,
                speech: Boolean,
                clip: AudioClip = AndroidAudioClip(),
                transfer: AudioTransfer = HttpAudioTransfer(MAX_AUDIO_BYTES),
            ) = DownloadedAudioRun(
                url = url,
                createTemp = { File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, cacheDir) },
                transfer = transfer,
                clip = clip,
                preparation = if (speech) AndroidPcmAudioPreparation() else null,
            )
        }
    }

    /** Home Assistant's media: a short sound from a prepared copy, everything else straight from its URL. */
    internal fun mediaStreams(cacheDir: File, scope: CoroutineScope, post: (() -> Unit) -> Unit) = MediaStreamFactory { url, onPrepared, onEnded ->
        PreparedMediaStream(
            scope = scope,
            createRun = { clip ->
                DownloadedAudioRun(
                    url = url,
                    createTemp = { File.createTempFile(TEMP_PREFIX, TEMP_SUFFIX, cacheDir) },
                    transfer = HttpAudioTransfer(
                        MAX_SHORT_MEDIA_BYTES,
                        downloadTimeoutMs = SHORT_MEDIA_TIMEOUT_MS,
                        requireLength = !isGeneratedSpeech(url),
                    ),
                    clip = clip,
                    preparation = AndroidPcmAudioPreparation(MAX_MEDIA_DECODE_US),
                )
            },
            open = ::AndroidMediaStream,
            url = url,
            onPrepared = onPrepared,
            onEnded = onEnded,
            post = post,
        )
    }

    /** Home Assistant sends speech as it is made, so its length is not declared; it always ends. */
    internal fun isGeneratedSpeech(url: String): Boolean =
        runCatching { URL(url).path.contains("/api/tts_proxy/") }.getOrDefault(false)

    internal fun cleanupStale(cacheDir: File): Int {
        val stale = cacheDir.listFiles { file ->
            file.isFile && file.name.startsWith(TEMP_PREFIX) && file.name.endsWith(TEMP_SUFFIX)
        }.orEmpty()
        return stale.count { it.delete() }
    }
}

internal interface AudioTransfer : AutoCloseable {
    fun download(url: String, destination: File)
    fun cancel()
}

internal interface AudioClip {
    suspend fun play(file: File)
    fun cancel()
    suspend fun close()
}

internal class DownloadedAudioRun(
    private val url: String,
    private val createTemp: () -> File,
    private val transfer: AudioTransfer,
    private val clip: AudioClip,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val preparation: AudioPlaybackPreparation? = null,
) : AudioPlaybackRun {
    override suspend fun execute() {
        // Set where the file is made: a run stopped at that moment never gets it back, but must still delete it.
        var temp: File? = null
        var prepared: File? = null
        try {
            val file = withContext(dispatcher) { createTemp().also { temp = it } }
            withContext(dispatcher) { transfer.download(url, file) }
            coroutineContext.ensureActive()
            if (preparation != null) {
                withContext(dispatcher) {
                    val destination = File.createTempFile(AudioPlayer.TEMP_PREFIX, AudioPlayer.TEMP_SUFFIX, file.parentFile)
                    prepared = destination
                    preparation.prepare(file, destination)
                }
            }
            coroutineContext.ensureActive()
            clip.play(prepared ?: file)
        } finally {
            withContext(NonCancellable + dispatcher) {
                runCatching { transfer.close() }
                runCatching { clip.close() }
                prepared?.delete()
                temp?.delete()
            }
        }
    }

    override fun cancel() {
        runCatching { transfer.cancel() }
        runCatching { preparation?.cancel() }
        runCatching { clip.cancel() }
    }
}

internal class HttpAudioTransfer(
    private val maxBytes: Long,
    private val openConnection: (URL) -> HttpURLConnection = { url -> url.openConnection() as HttpURLConnection },
    private val downloadTimeoutMs: Long = DOWNLOAD_TIMEOUT_MS,
    private val nanoTime: () -> Long = System::nanoTime,
    private val followRedirects: Boolean = true,
    /** Refuse a source that declares no length before reading it: it may never end. */
    private val requireLength: Boolean = false,
) : AudioTransfer {
    private val cancelled = AtomicBoolean(false)
    private val connection = AtomicReference<HttpURLConnection?>()
    private val input = AtomicReference<InputStream?>()

    init {
        require(maxBytes in 0 until Long.MAX_VALUE)
        require(downloadTimeoutMs > 0L)
    }

    override fun download(url: String, destination: File) {
        val parsed = URL(url)
        require(parsed.protocol == "http" || parsed.protocol == "https") { "audio URL must use http or https" }
        if (cancelled.get()) throw CancellationException("audio transfer cancelled")
        val conn = openConnection(parsed)
        check(connection.compareAndSet(null, conn)) { "audio transfer already started" }
        try {
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = followRedirects
            if (cancelled.get()) throw CancellationException("audio transfer cancelled")
            if (!followRedirects && conn.responseCode in 300..399) {
                conn.closeBody()
                throw IOException("audio download redirected")
            }
            val declared = conn.contentLengthLong
            if (requireLength && declared < 0) {
                conn.closeBody()
                throw IOException("audio length not declared")
            }
            if (declared > maxBytes) {
                conn.closeBody()
                throw io.panelassistant.android.util.ByteLimitExceeded(maxBytes)
            }
            val stream = try {
                conn.inputStream
            } catch (refused: java.io.IOException) {
                conn.closeBody()
                throw refused
            }
            input.set(stream)
            if (cancelled.get()) throw CancellationException("audio transfer cancelled")
            val deadlineNanos = nanoTime() + downloadTimeoutMs * 1_000_000L
            DeadlineInputStream(stream, deadlineNanos, nanoTime).use { source ->
                destination.outputStream().use { output -> BoundedStreams.copy(source, output, maxBytes) }
            }
        } finally {
            runCatching { input.getAndSet(null)?.close() }
            connection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        runCatching { input.getAndSet(null)?.close() }
        runCatching { connection.getAndSet(null)?.disconnect() }
    }

    override fun close() = cancel()

    private companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 15_000
        const val DOWNLOAD_TIMEOUT_MS = 120_000L
    }

    private class DeadlineInputStream(
        source: InputStream,
        private val deadlineNanos: Long,
        private val nanoTime: () -> Long,
    ) : FilterInputStream(source) {
        override fun read(): Int {
            checkDeadline()
            return super.read()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            checkDeadline()
            return super.read(buffer, offset, length)
        }

        private fun checkDeadline() {
            if (nanoTime() - deadlineNanos >= 0L) throw AudioDownloadDeadlineExceeded()
        }
    }
}

internal class AudioDownloadDeadlineExceeded : IOException("audio download deadline exceeded")

/** The last step between Android's prepared callback and the speaker. */
internal class PreparedAudioStart(private val canStart: () -> Boolean) {
    @Volatile var cancelled = false
        private set

    @Synchronized
    fun cancel() {
        cancelled = true
    }

    fun startIfAllowed(start: () -> Unit): Boolean {
        if (cancelled || !canStart()) return false
        // Let Stop mark the clip cancelled during policy checks. Once playback is ready, serialize
        // the actual start with cancellation so the speaker cannot start after Stop returns.
        synchronized(this) {
            if (cancelled) return false
            start()
        }
        return true
    }
}

/** Keeps all MediaPlayer state transitions on Android's main looper and makes release awaitable. */
internal class AndroidAudioClip(
    private val usage: Int = AudioAttributes.USAGE_MEDIA,
    private val contentType: Int = AudioAttributes.CONTENT_TYPE_SPEECH,
    canStart: () -> Boolean = { true },
    /** A reply or announcement that follows adaptive volume; chimes, notifications and media never do. */
    private val adaptive: Boolean = false,
) : AudioClip {
    private val preparedStart = PreparedAudioStart(canStart)
    private val player = AtomicReference<MediaPlayer?>()
    private val owner = Handler(Looper.getMainLooper())

    override suspend fun play(file: File) = withContext(Dispatchers.Main.immediate) {
        playOnOwner(file)
    }

    private suspend fun playOnOwner(file: File) = suspendCancellableCoroutine<Unit> { continuation ->
        val mediaPlayer = MediaPlayer()
        val finished = AtomicBoolean(false)

        fun releaseOwned() {
            if (player.compareAndSet(mediaPlayer, null)) runCatching { mediaPlayer.release() }
        }

        fun finish(error: Throwable? = null) {
            if (!finished.compareAndSet(false, true)) return
            releaseOwned()
            if (!continuation.isActive) return
            when {
                preparedStart.cancelled -> continuation.cancel(CancellationException("audio playback cancelled"))
                error != null -> continuation.resumeWithException(error)
                else -> continuation.resume(Unit)
            }
        }

        if (!player.compareAndSet(null, mediaPlayer)) {
            runCatching { mediaPlayer.release() }
            throw IllegalStateException("audio player already active")
        }
        continuation.invokeOnCancellation {
            preparedStart.cancel()
            owner.post { releaseOwned() }
        }
        try {
            mediaPlayer.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(contentType)
                    .build(),
            )
            // Only a reply or announcement follows adaptive volume; notifications and chimes keep their level.
            val gain = if (adaptive) io.panelassistant.android.audio.SpeechGain.now() else 1f
            mediaPlayer.setVolume(gain, gain)
            mediaPlayer.setOnPreparedListener { prepared ->
                runCatching {
                    if (!preparedStart.startIfAllowed(prepared::start)) finish()
                }.onFailure(::finish)
            }
            // Prepared audio contains silent frames after speech, keeping the output stream alive
            // through the final syllable. Delaying release after EOS cannot keep that stream running.
            mediaPlayer.setOnCompletionListener { finish() }
            mediaPlayer.setOnErrorListener { _, what, extra ->
                finish(IOException("MediaPlayer error what=$what extra=$extra"))
                true
            }
            mediaPlayer.setDataSource(file.absolutePath)
            if (preparedStart.cancelled) finish() else mediaPlayer.prepareAsync()
        } catch (error: Throwable) {
            finish(error)
        }
    }

    override fun cancel() {
        preparedStart.cancel()
        if (Looper.myLooper() == owner.looper) releaseCurrent() else owner.post { releaseCurrent() }
    }

    override suspend fun close() {
        preparedStart.cancel()
        if (player.get() == null) return
        withContext(Dispatchers.Main.immediate) { releaseCurrent() }
    }

    private fun releaseCurrent() {
        runCatching { player.getAndSet(null)?.release() }
    }

}

/**
 * One `MediaPlayer` streaming its data source directly, so an endless stream plays. Created on the main
 * looper, which is where `MediaPlayer` then delivers its callbacks. Errors log codes only: the data
 * source is a signed Home Assistant URL.
 */
internal class AndroidMediaStream(
    url: String,
    onPrepared: () -> Unit,
    onEnded: () -> Unit,
) : io.panelassistant.android.media.MediaStream {
    private val player = MediaPlayer()

    init {
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            player.setOnPreparedListener { onPrepared() }
            player.setOnCompletionListener { onEnded() }
            player.setOnErrorListener { _, what, extra ->
                android.util.Log.w("ha-paneld/media", "media stream error what=$what extra=$extra")
                onEnded()
                true
            }
            player.setDataSource(url)
            player.prepareAsync()
        } catch (error: Throwable) {
            runCatching { player.release() }
            throw error
        }
    }

    override fun start() = player.start()
    override fun pause() = player.pause()
    override fun release() = player.release()
    override val durationMs: Int get() = runCatching { player.duration }.getOrDefault(-1)
}

/**
 * Plays a short sound from a copy with silence after it. Some firmware players pause the speaker once they
 * have read the last sample, with up to half a second still waiting to be heard; the silence is lost instead.
 * A compressed sound too long to decode first plays from its copy without the silence, and a source that is
 * endless, large or cannot be fetched plays straight from [url].
 */
internal class PreparedMediaStream(
    scope: CoroutineScope,
    createRun: (AudioClip) -> AudioPlaybackRun,
    private val open: (source: String, onPrepared: () -> Unit, onEnded: () -> Unit) -> MediaStream,
    private val url: String,
    private val onPrepared: () -> Unit,
    private val onEnded: () -> Unit,
    /** Runs a block on the main thread, where `MediaPlayer` is made and [MediaStream] is called. */
    private val post: (() -> Unit) -> Unit,
    io: CoroutineDispatcher = Dispatchers.IO,
) : MediaStream {
    // Both belong to the main thread.
    private var stream: MediaStream? = null
    private var released = false

    // Never waits for the main thread, which waits for this job when the service ends.
    private val job = scope.launch(io) {
        val copy = createRun(object : AudioClip {
            override suspend fun play(file: File) {
                val finished = CompletableDeferred<Unit>()
                post {
                    if (!released) {
                        runCatching { stream = open(file.absolutePath, onPrepared) { finished.complete(Unit) } }
                            .onFailure(finished::completeExceptionally)
                    }
                }
                finished.await()
            }
            override fun cancel() = Unit
            override suspend fun close() = Unit
        })
        // However this job is cancelled, its connection closes at once, so a stalled read cannot hold it.
        val closer = launch(start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { copy.cancel() }
        }
        val played = try {
            copy.execute()
            true
        } catch (_: Exception) {
            // A download closed by release fails like any other: only a stream still wanted plays directly.
            ensureActive()
            false
        }
        closer.cancel()
        post {
            when {
                released -> Unit
                played -> onEnded()
                else -> runCatching { stream = open(url, onPrepared, onEnded) }.onFailure { onEnded() }
            }
        }
    }

    override fun start() { stream?.start() }
    override fun pause() { stream?.pause() }
    override fun release() {
        released = true
        job.cancel()
        stream?.release()
        stream = null
    }
    override val durationMs: Int get() = stream?.durationMs ?: -1
}
