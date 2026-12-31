package io.panelassistant.android.assist

import io.panelassistant.android.audio.MicrophoneGain
import io.panelassistant.android.audio.MicrophoneSource
import io.panelassistant.android.audio.PcmConsumer
import io.panelassistant.android.audio.PcmFrame
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import kotlinx.coroutines.channels.Channel
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The sound of one wake, snapshotted at the hit that started a conversation; saved when that conversation ends, and
 * only if [owner], the Home Assistant owner whose grant it was recorded under, still owns the queue.
 */
internal class WakeClipTake(val samples: ShortArray, val activation: WakeWordActivation, val recordedAtMs: Long, val owner: String? = null)

/** One clip's bytes to PUT to its upload slot; [WakeClips.uploaded] reports how it went. */
internal class WakeClipUpload(val clip: String, val path: String, val token: String, val bytes: ByteArray)

/**
 * Wake clips (protocol section 29): while the owner's `voice_wake_clips_until` is in the future and the last accepted
 * Panel Assistant hello granted `wake_clips` (remembered across a disconnect and a restart, so a Home Assistant outage
 * fills the queue rather than losing wakes), keep the last 3 s the wake-word listener heard, and hand each clip that
 * started a conversation to Panel Assistant, one request at a time, oldest first. The panel only queues: at most
 * [maxClips] in [directory] (outside every backup), nothing saved while that is full or storage is under pressure,
 * and a clip is deleted once Panel Assistant confirms storing it.
 *
 * The audio never rides a session frame (Home Assistant Core logs frames in full at DEBUG): a report carries the
 * metadata, Panel Assistant answers with a one-use upload path, the transport PUTs the WAV there ([takeUpload],
 * [uploaded]), and the report is repeated naming that path. The queue and the grant belong to the Home Assistant owner
 * they were recorded under; an accepted hello from another owner deletes them.
 */
internal class WakeClips @JvmOverloads constructor(
    private val directory: File,
    /** The owner's end time, epoch milliseconds; 0 is off. */
    private val until: () -> Long,
    private val versionCode: Int,
    private val storagePressure: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxClips: Int = MAX_CLIPS,
    private val sync: (FileOutputStream) -> Unit = { it.fd.sync() },
    /** Saves the two markers; a clip is only worth [sync], which skips the directory's own sync. */
    private val files: DurableFiles = DeviceFiles,
    private val newId: () -> String = ::randomClipId,
    /** The panel offers a microphone, without which the hello makes no `wake_clips` offer. */
    private val microphone: () -> Boolean = { true },
    /** The configured Home Assistant account's owner key; the end time is the consent of the account that set it. */
    private val configuredOwner: () -> String? = { null },
    /**
     * Sets the end time to 0: a hello from an account other than the one that opted in ends that opt-in. Never called
     * under this monitor, which the settings listener takes inside a configuration commit ([consentChanged]). So the
     * new account may opt in first: the write asks `unclaimed` under the configuration lock and leaves its end time.
     */
    private val endConsent: (unclaimed: () -> Boolean) -> Unit = {},
    /** The capture clock [PcmFrame.timestampNs] is read from. */
    private val nanoTime: () -> Long = System::nanoTime,
) {
    private class Entry(val id: String, val recordedAtMs: Long, val metadata: JSONObject)
    /** A report awaiting its result; [upload] is the path a confirming report (step 3) names, null for step 1. */
    private class Pending(val id: Long, val clip: String, val deadline: Long, val upload: String?)

    private val entries = ArrayList<Entry>()
    /** The last accepted hello's grant, kept in [grantMarker] so it outlives a disconnect and a restart. */
    @Volatile private var granted = false
    /** The owner key the queue and the grant belong to, kept in [grantMarker] beside the grant. */
    @Volatile private var owner: String? = null
    /** A Panel Assistant session is live: hand-over needs it, capture does not. */
    @Volatile private var connected = false
    private var pending: Pending? = null
    /** The head clip's upload slot, from the answer to step 1 until the PUT ends; a session change abandons it. */
    private var upload: WakeClipUpload? = null
    private var uploadTaken = false
    /** The PUT finished; the next report confirms this path. */
    private var confirm: WakeClipUpload? = null
    private var retryAt = 0L
    private var failures = 0
    @Volatile private var lastHandoverMs: Long? = null

    /** Wakes the transport loop when a clip is queued or a result frees the next one. */
    val wake = Channel<Unit>(Channel.CONFLATED)

    /** The owner key the end time was set under, kept in [consentMarker]; another account's end time is no consent. */
    @Volatile private var consentOwner: String? = null

    /** Moves on every consent write and every grant: a tap's ring holds sound from one epoch only, so none heard while Off or past the end time outlives a reopening. */
    @Volatile private var consentEpoch = 0

    /**
     * The capture time of the latest consent write or grant. Frames reach the tap through a queue, so one captured
     * before it can arrive after it; a frame is kept only if its capture began at or after this moment.
     */
    @Volatile private var epochStartNs = Long.MIN_VALUE

    init {
        load()
        owner = runCatching { grantMarker.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
        granted = owner != null
        consentOwner = runCatching { consentMarker.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /**
     * An admitted write of the end time (the panel's own screen or the Panel Assistant sidebar): it is the consent of the
     * account configured now, and only of that account. A later change of account leaves it with the earlier one.
     */
    @Synchronized fun consentChanged() {
        val key = configuredOwner()?.takeIf { until() > 0L }
        consentOwner = key
        epochStartNs = nanoTime()
        consentEpoch++
        mark(consentMarker, key)
    }

    private val consentMarker get() = File(directory.parentFile, directory.name + CONSENT_MARKER_SUFFIX)

    /** The end time when the configured account set it, else 0: a new account inherits no earlier opt-in. */
    private fun consentedUntil(): Long {
        val consented = consentOwner ?: return 0L
        return if (consented == configuredOwner()) until() else 0L
    }

    /**
     * An accepted hello's grant, for the Home Assistant owner [ownerKey] names. Clips recorded under any other owner are
     * deleted first, granted or not, so one home's audio never reaches another. Capture needs the grant; hand-over
     * also needs the session to be live.
     */
    fun grant(on: Boolean, ownerKey: String) {
        if (grantEndsConsent(on, ownerKey)) endConsent { consentOwner == null }
    }

    /** Applies the grant; true when it dropped another account's opt-in, whose end time is still stored. */
    @Synchronized private fun grantEndsConsent(on: Boolean, ownerKey: String): Boolean {
        for (entry in entries.filter { it.metadata.optString(OWNER) != ownerKey }) remove(entry.id)
        val foreignConsent = consentOwner.let { it != null && it != ownerKey }
        if (foreignConsent) {
            consentOwner = null
            mark(consentMarker, null)
        }
        owner = ownerKey
        epochStartNs = nanoTime()
        consentEpoch++
        remember(on)
        connected = true
        abandon()
        if (on) wake.trySend(Unit)
        return foreignConsent
    }

    /** The session ended. The grant stays, so clips keep queuing until Panel Assistant is back or the queue is full. */
    @Synchronized fun disconnect() {
        connected = false
        abandon()
    }

    /** An outstanding request and any upload slot die with their session; the next attempt starts at step 1. */
    private fun abandon() {
        pending = null
        upload = null
        confirm = null
    }

    /** Beside the queue rather than in it, so it is never taken for a clip; `no_backup` like the queue. */
    private val grantMarker get() = File(directory.parentFile, directory.name + GRANT_MARKER_SUFFIX)

    private fun remember(on: Boolean) {
        val key = owner
        granted = on && key != null
        mark(grantMarker, key.takeIf { granted })
    }

    /** A marker names its owner or does not exist. Every accepted hello repeats the grant, so an unchanged one is not written. */
    private fun mark(marker: File, owner: String?) {
        runCatching {
            if (owner == null) {
                if (files.delete(marker)) files.syncDirectory(marker.parentFile!!)
            } else if (!marker.isFile || marker.readText() != owner) {
                files.replace(marker, owner.toByteArray())
            }
        }
    }

    val isGranted: Boolean get() = granted

    /** Whether the hello offers `wake_clips`. */
    fun offered(): Boolean = microphone()

    /** The grant came from the account that opted in: until that account's hello, an earlier account's grant keeps nothing. */
    private fun grantedToConsent(): Boolean = granted && owner == consentOwner

    private fun windowOpen(): Boolean = grantedToConsent() && clock() < consentedUntil()

    /** Why saving is paused while the window is open, or null when a clip would be kept. */
    private fun pausedReason(): String? = when {
        !grantedToConsent() -> PAUSED_NOT_GRANTED
        size() >= maxClips -> PAUSED_QUEUE_FULL
        storagePressure() -> PAUSED_STORAGE_PRESSURE
        else -> null
    }

    /** A clip taken now would be kept. */
    fun collecting(): Boolean = windowOpen() && pausedReason() == null

    @Synchronized fun size(): Int = entries.size

    /** Collection and live verification share one ring. Only collection can save a clip. */
    fun tap(listener: PcmConsumer): Tap = Tap(listener)

    inner class Tap internal constructor(private val listener: PcmConsumer) : PcmConsumer {
        private var ring: ShortArray? = null
        /** The owner the ring's samples were heard under; audio is never carried from one owner to the next. */
        private var ringOwner: String? = null
        private var ringEpoch = -1
        private var seenEpoch = -1
        private var next = 0
        private var expectedNs = Long.MIN_VALUE
        private var checkedAtNs = Long.MIN_VALUE
        private var open = false
        // Independent tail lengths: neither request may include samples heard only for the other.
        private var collectible = 0
        private var verified = 0
        var verifying = false

        override fun onFrame(frame: PcmFrame) {
            val now = nanoTime()
            val epoch = consentEpoch
            // A consent or grant change is checked at the next frame, not after the cache's second.
            if (epoch != seenEpoch || checkedAtNs == Long.MIN_VALUE || now - checkedAtNs >= WINDOW_CHECK_NS) {
                seenEpoch = epoch
                checkedAtNs = now
                open = windowOpen()
            }
            // Judged by capture time, not delivery time: a frame queued while the window was closed stays out of it.
            val collect = open && frame.timestampNs >= epochStartNs
            if (collect || verifying) {
                record(frame, epoch)
                collectible = if (collect) minOf(RING_SAMPLES, collectible + frame.samples.size) else 0
                verified = if (verifying) minOf(RING_SAMPLES, verified + frame.samples.size) else 0
            } else if (ring != null) {
                ring = null
                restart()
            }
            // After the frame is in the ring: a hit this frame completes is snapshotted ending with it.
            listener.onFrame(frame)
        }

        override fun onDropped(count: Int) {
            restart()
            listener.onDropped(count)
        }

        override fun onReset() {
            restart()
            listener.onReset()
        }

        // Back from a turn: the clip starts afresh, and the listener hears a resume, not a restart and its warm-up.
        override fun onResumed() {
            restart()
            listener.onResumed()
        }

        private fun restart() {
            collectible = 0
            verified = 0
            next = 0
            expectedNs = Long.MIN_VALUE
        }

        private fun record(frame: PcmFrame, epoch: Int) {
            val buffer = ring ?: ShortArray(RING_SAMPLES).also { ring = it; restart() }
            // A hello from another Home Assistant owner, or any consent write, starts the clip afresh: none of the
            // earlier sound is theirs, and none heard while the window was closed is kept once it reopens.
            val heardFor = owner
            if (heardFor != ringOwner || epoch != ringEpoch) {
                restart()
                ringOwner = heardFor
                ringEpoch = epoch
            }
            // A gap in capture time (a lease paused for a conversation) starts the clip afresh rather than splicing.
            if (expectedNs != Long.MIN_VALUE && (frame.timestampNs < expectedNs - GAP_NS || frame.timestampNs > expectedNs + GAP_NS)) restart()
            expectedNs = frame.timestampNs + frame.samples.size * 1_000_000_000L / MicrophoneSource.SAMPLE_RATE_HZ
            for (sample in frame.samples) {
                buffer[next] = sample
                next = (next + 1) % buffer.size
            }
        }

        /** The sound up to the hit [activation] reports, called on the capture thread inside the hit's frame. */
        fun take(activation: WakeWordActivation): WakeClipTake? {
            val heardFor = ringOwner
            if (collectible == 0 || heardFor != owner || ringEpoch != consentEpoch || !collecting()) return null
            return WakeClipTake(snapshot(collectible), activation, clock(), heardFor)
        }

        fun preRoll(gainDb: Int): ShortArray? {
            if (!verifying || verified == 0) return null
            val samples = snapshot(verified)
            MicrophoneGain.applyInPlace(samples, samples.size, MicrophoneGain.factorFor(gainDb))
            return samples
        }

        private fun snapshot(count: Int): ShortArray {
            val buffer = checkNotNull(ring)
            val start = (next - count + buffer.size) % buffer.size
            return ShortArray(count) { buffer[(start + it) % buffer.size] }
        }
    }

    /** The conversation [take] started has ended; keep its clip unless the queue is full or storage is short. */
    fun finished(take: WakeClipTake, commandFollowed: Boolean) {
        if (storagePressure()) return
        synchronized(this) {
            if (entries.size >= maxClips) return
            // A hello from another owner since the wake: the clip is not this owner's to keep.
            val owner = take.owner?.takeIf { it == this@WakeClips.owner } ?: return
            val id = newId()
            val metadata = JSONObject()
                .put("clip", id)
                .put("recorded_at", iso(take.recordedAtMs))
                .put("recorded_at_ms", take.recordedAtMs)
                .put("wake_word", take.activation.modelId.take(64))
                .put("phrase", take.activation.phrase.take(128))
                .put("score", (take.activation.probability ?: 0f).toDouble().coerceIn(0.0, 1.0))
                .put("cutoff", (take.activation.cutoff ?: 0f).toDouble().coerceIn(0.0, 1.0))
                .put("command_followed", commandFollowed)
                .put("version_code", versionCode)
                .put(OWNER, owner)
            val saved = runCatching {
                directory.mkdirs()
                writeAtomically(File(directory, "$id.wav"), wav(take.samples))
                writeAtomically(File(directory, "$id.json"), metadata.toString().toByteArray(Charsets.UTF_8))
            }
            if (saved.isFailure) {
                // A failed save stores nothing: neither half of the pair (each write removes its own temp).
                File(directory, "$id.wav").delete()
                File(directory, "$id.json").delete()
                return
            }
            entries += Entry(id, take.recordedAtMs, metadata)
        }
        wake.trySend(Unit)
    }

    /**
     * The next `report_wake_clip` request, or null when none is due: the head clip's metadata with its WAV's `sha256`
     * and `bytes` (never the audio), plus `upload` once its bytes are in the slot Panel Assistant opened.
     */
    @Synchronized fun next(id: Long, now: Long, session: String, type: String): String? {
        if (!granted || !connected || pending != null || upload != null || now < retryAt) return null
        while (true) {
            val entry = entries.firstOrNull() ?: return null
            val bytes = runCatching { File(directory, "${entry.id}.wav").readBytes() }.getOrNull()
            if (bytes == null) {
                remove(entry.id)
                continue
            }
            val confirming = confirm?.takeIf { it.clip == entry.id }?.path
            confirm = null
            val frame = JSONObject(entry.metadata.toString())
            frame.remove("recorded_at_ms")
            frame.remove(OWNER)
            frame.put("id", id).put("type", type).put("session", session)
                .put("sha256", sha256(bytes))
                .put("bytes", bytes.size)
            if (confirming != null) frame.put("upload", confirming)
            pending = Pending(id, entry.id, now + ACK_TIMEOUT_MS, confirming)
            return frame.toString()
        }
    }

    /** The upload slot's PUT for the transport to make off its session loop, once; null when none is due. */
    @Synchronized fun takeUpload(): WakeClipUpload? {
        if (uploadTaken) return null
        return upload?.also { uploadTaken = true }
    }

    /** [put]'s PUT ended; a success confirms it with the next report, a failure starts again at step 1 after a backoff. */
    @Synchronized fun uploaded(put: WakeClipUpload, ok: Boolean, now: Long) {
        // The session that opened the slot ended meanwhile: its abandon() already restarts at step 1.
        if (upload !== put) return
        upload = null
        uploadTaken = false
        if (ok) confirm = put else backoff(now)
        wake.trySend(Unit)
    }

    /**
     * The answer to request [id]; false when it is not ours. A stored answer naming the clip deletes it, as does
     * `wake_clip_invalid`, which no resend can fix; an upload path answering step 1 opens the PUT; anything else
     * keeps the clip for a later retry.
     */
    @Synchronized fun result(id: Long, now: Long, success: Boolean, result: JSONObject?, errorCode: String?): Boolean {
        val request = pending?.takeIf { it.id == id } ?: return false
        pending = null
        val slot = (result?.opt("upload") as? String)?.takeIf { success && request.upload == null && result.opt("clip") == request.clip }
        when {
            success && result?.opt("clip") == request.clip && result.opt("stored") == true -> {
                remove(request.clip)
                lastHandoverMs = clock()
                failures = 0
                retryAt = 0L
            }
            slot != null -> {
                // Only a path under the blob view, resolved against this panel's own Home Assistant.
                val token = slot.takeIf { it.startsWith(BLOB_PATH) }?.let { PanelAssistantBlobs.validToken(it.removePrefix(BLOB_PATH)) }
                val bytes = token?.let { runCatching { File(directory, "${request.clip}.wav").readBytes() }.getOrNull() }
                if (token != null && bytes != null) {
                    upload = WakeClipUpload(request.clip, slot, token, bytes)
                    uploadTaken = false
                } else {
                    backoff(now)
                }
            }
            !success && errorCode == CODE_INVALID -> {
                remove(request.clip)
                failures = 0
                retryAt = 0L
            }
            // Panel Assistant no longer grants this session: keep the clip and wait for a hello that grants again.
            !success && errorCode == CODE_NOT_GRANTED -> remember(false)
            else -> backoff(now)
        }
        wake.trySend(Unit)
        return true
    }

    /** An unanswered request is kept for a later retry; the session itself is not at fault. */
    @Synchronized fun expire(now: Long) {
        val request = pending ?: return
        if (now < request.deadline) return
        pending = null
        backoff(now)
    }

    /** When the transport loop should look again, or null. */
    @Synchronized fun deadline(): Long? = pending?.deadline
        ?: retryAt.takeIf { granted && connected && upload == null && it > 0L && entries.isNotEmpty() }

    private fun backoff(now: Long) {
        failures = (failures + 1).coerceAtMost(BACKOFF_STEPS)
        retryAt = now + minOf(BACKOFF_MAX_MS, BACKOFF_BASE_MS shl (failures - 1))
    }

    private fun remove(clip: String) {
        entries.removeAll { it.id == clip }
        File(directory, "$clip.json").delete()
        File(directory, "$clip.wav").delete()
    }

    /** What the Voice card shows: `wake_clips` in `voice.microphone`. */
    fun status(): JSONObject {
        val until = consentedUntil()
        val now = clock()
        val on = until > now
        return JSONObject()
            .put("available", granted)
            .put("until", if (on) until else 0L)
            .put("collecting", on && collecting())
            .put("queued", size())
            .put("max", maxClips)
            .put("paused", if (on) pausedReason() ?: JSONObject.NULL else JSONObject.NULL)
            .put("last_handover", lastHandoverMs ?: JSONObject.NULL)
    }

    private fun load() {
        val files = directory.listFiles() ?: return
        val loaded = ArrayList<Entry>()
        for (file in files) {
            val name = file.name
            when {
                name.endsWith(".tmp") -> file.delete()
                name.endsWith(".json") -> {
                    val id = name.removeSuffix(".json")
                    val metadata = runCatching { JSONObject(file.readText()) }.getOrNull()
                    if (metadata == null || metadata.optString("clip") != id || !File(directory, "$id.wav").isFile) {
                        file.delete()
                        File(directory, "$id.wav").delete()
                    } else {
                        loaded += Entry(id, metadata.optLong("recorded_at_ms"), metadata)
                    }
                }
                name.endsWith(".wav") -> if (!File(directory, name.removeSuffix(".wav") + ".json").isFile) file.delete()
            }
        }
        loaded.sortWith(compareBy<Entry> { it.recordedAtMs }.thenBy { it.id })
        entries += loaded
    }

    /** Writes through a temp file renamed into place; any failure, the write's or the sync's, deletes the temp. */
    private fun writeAtomically(target: File, bytes: ByteArray) {
        val temp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.flush()
                sync(out)
            }
            if (!temp.renameTo(target)) throw java.io.IOException("could not save ${target.name}")
        } catch (failure: Throwable) {
            temp.delete()
            throw failure
        }
    }

    companion object {
        const val MAX_CLIPS = 25
        /** 3.0 s of 16 kHz mono. */
        const val RING_SAMPLES = 3 * MicrophoneSource.SAMPLE_RATE_HZ
        const val MAX_WINDOW_MS = 7L * 24 * 60 * 60 * 1000
        const val CODE_INVALID = "wake_clip_invalid"
        const val CODE_NOT_GRANTED = "wake_clips_not_granted"
        /** Names the file present while the last accepted hello granted `wake_clips`. */
        const val GRANT_MARKER_SUFFIX = ".granted"
        const val CONSENT_MARKER_SUFFIX = ".consent"
        /** Each clip's metadata key for the owner it was recorded under; never sent. */
        const val OWNER = "owner"
        private const val BLOB_PATH = PanelAssistantBlobs.PATH
        /** The WAV's content type at its upload slot. */
        const val CONTENT_TYPE = "audio/wav"
        const val PAUSED_QUEUE_FULL = "queue_full"
        const val PAUSED_STORAGE_PRESSURE = "storage_pressure"
        const val PAUSED_NOT_GRANTED = "not_granted"
        /** As for log batches. */
        const val ACK_TIMEOUT_MS = 15_000L
        /** The transport owner's reconnect backoff, so an unanswering Panel Assistant is never asked in a loop. */
        private const val BACKOFF_BASE_MS = 1_000L
        private const val BACKOFF_MAX_MS = 60_000L
        private const val BACKOFF_STEPS = 7
        /**
         * Frames are stamped when each read starts, so stamps wander by tens of milliseconds; a lease paused for a
         * conversation leaves a gap of seconds (MicrophoneFanOut reports no drop for it).
         */
        private const val GAP_NS = 250_000_000L
        private const val WINDOW_CHECK_NS = 1_000_000_000L

        private val random = SecureRandom()

        fun randomClipId(): String {
            val bytes = ByteArray(16).also(random::nextBytes)
            return bytes.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
        }

        fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

        private fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(ms))

        /** A RIFF/WAVE PCM file: 1 channel, 16 kHz, 16 bits. */
        fun wav(samples: ShortArray): ByteArray {
            val data = samples.size * 2
            val out = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            out.put("RIFF".toByteArray(Charsets.US_ASCII)).putInt(36 + data).put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII)).putInt(16).putShort(1).putShort(1)
                .putInt(MicrophoneSource.SAMPLE_RATE_HZ).putInt(MicrophoneSource.SAMPLE_RATE_HZ * 2).putShort(2).putShort(16)
            out.put("data".toByteArray(Charsets.US_ASCII)).putInt(data)
            for (sample in samples) out.putShort(sample)
            return out.array()
        }
    }
}
