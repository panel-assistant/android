package io.panelassistant.android.assist

import io.panelassistant.android.PanelTokens
import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.Handler
import android.util.Log
import java.io.File

/**
 * How the panel shows it is listening: the Voice Preview Edition's wake sound, and a ripple, edge glow and
 * the [conversation] card over the dashboard while ha-paneld's own dashboard is on screen. A panel showing
 * another app's dashboard can still sound the chime.
 */
internal object VoiceAttention {
    private const val TAG = "ha-paneld/voice"
    private const val WAKE_SOUND = "voice/wake_word_triggered.flac"
    private const val THINKING_SOUND = "voice/assist_thinking.flac"
    private const val CHIME_TAIL_NS = 100_000_000L

    /** Before Home Assistant has assigned any, and for a wake word it has not coloured. */
    const val DEFAULT_COLOR = PanelTokens.Overlay.VOICE_ATTENTION

    /** Set by the dashboard while it is resumed, so the ripple is drawn in its own window. */
    @Volatile
    var ripple: (() -> Unit)? = null

    data class Halo(val color: Int, val breathing: Boolean)

    /** The resumed dashboard reads the latest halo on its UI thread. */
    @set:Synchronized var haloChanged: (() -> Unit)? = null
        set(value) {
            // A retained page can still be ringing on resume. Hiding never renews the deadline.
            val previous = field
            field = value
            updateHalo(value ?: previous)
        }
    @Volatile var halo: Halo? = null
        private set

    private var attending = false
    private var playingBroadcast = false
    private var ringHandler: Handler? = null
    private val ringExpired = Runnable { stopRinging() }

    private fun updateHalo(changed: (() -> Unit)? = haloChanged) {
        val next = when {
            playingBroadcast || (ringHandler != null && haloChanged != null) -> Halo(PanelTokens.Overlay.PERSON_ATTENTION, breathing = false)
            attending -> Halo(color, breathing = true)
            else -> null
        }
        if (halo == next) return
        halo = next
        changed?.invoke()
    }

    /** The page repeats every three seconds. A lost page cannot leave the edges lit. */
    @Synchronized fun ring(main: Handler) {
        ringHandler?.removeCallbacks(ringExpired)
        ringHandler = if (main.postDelayed(ringExpired, 4_000L)) main else null
        updateHalo()
    }

    @Synchronized fun stopRinging() {
        ringHandler?.removeCallbacks(ringExpired)
        ringHandler = null
        updateHalo()
    }

    /** Home Assistant's colour for each wake word's pipeline; every panel is sent the same ones. */
    @Volatile
    var colors: Map<String, Int> = emptyMap()

    /** The colour of the conversation now on screen: its wake word's pipeline's. */
    @Volatile
    var color: Int = DEFAULT_COLOR
        private set

    /** The exchange on screen: what was heard and answered. */
    val conversation = VoiceConversation(android.os.SystemClock::uptimeMillis)

    /** The Assist timers running for this panel, counted down over the dashboard. */
    val timers = VoiceTimers(android.os.SystemClock::elapsedRealtime)

    /** The assistant's phase changed; the dashboard shows whether it is still attending, and the step. */
    fun phase(state: VoiceState, broadcast: Boolean = false) {
        conversation.state(state)
        synchronized(this) {
            // RESPONDING precedes the speaker. Only actual playback lights a Broadcast.
            attending = state.inTurn && !broadcast
            updateHalo()
        }
    }

    /** Set by the dashboard while it is resumed: show or clear its mute chip, announcing a change. */
    @Volatile
    var muteShown: ((muted: Boolean, announce: Boolean) -> Unit)? = null

    @Volatile
    var muted = false
        private set

    /**
     * The panel's microphone mute as last read; the dashboard says so while muted. A change is announced;
     * a first reading only corrects what is shown, since it may follow a restart rather than a press.
     */
    fun microphoneMuted(now: Boolean, announce: Boolean) {
        muted = now
        muteShown?.invoke(now, announce)
    }

    /** Set by the dashboard while it is resumed: [broadcastFrom] or [microphoneOn] changed. */
    @Volatile
    var broadcastShown: (() -> Unit)? = null

    /** A Broadcast can play without a name. */
    @Volatile var broadcastFrom: String? = null
        private set

    @Synchronized fun broadcast(playing: Boolean, from: String?) {
        playingBroadcast = playing
        updateHalo()
        if (from == broadcastFrom) return
        broadcastFrom = from
        broadcastShown?.invoke()
    }

    /** This panel's microphone is open for somebody else to hear: a broadcast spoken here, or a conversation. */
    @Volatile
    var microphoneOn = false
        set(value) {
            field = value
            broadcastShown?.invoke()
        }

    private var pool: SoundPool? = null

    @Volatile
    private var wakeSound = 0

    @Volatile
    private var wakeSoundNs = 0L

    @Volatile
    private var thinkingSound = 0

    @Volatile
    private var thinkingStream = 0

    /** When the last chime started and when it ends, `System.nanoTime()` base; empty before any. */
    @Volatile
    var chime: LongRange = LongRange.EMPTY
        private set

    /** Load the sound once; a panel that cannot is silent rather than broken. */
    @Synchronized
    fun prepare(context: Context) {
        if (pool != null) return
        val built = SoundPool.Builder()
            .setMaxStreams(1)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .build()
        pool = built
        try {
            val copy = copied(context, WAKE_SOUND, "voice-wake.flac")
            wakeSound = built.load(copy.path, 1)
            wakeSoundNs = android.media.MediaMetadataRetriever().run {
                try {
                    setDataSource(copy.path)
                    (extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1_000_000L
                } finally {
                    release()
                }
            }
        } catch (failure: Exception) {
            Log.w(TAG, "wake sound unavailable: ${failure.javaClass.simpleName}")
        }
        try {
            thinkingSound = built.load(copied(context, THINKING_SOUND, "voice-thinking.flac").path, 1)
        } catch (failure: Exception) {
            Log.w(TAG, "thinking sound unavailable: ${failure.javaClass.simpleName}")
        }
    }

    /** The asset may be stored compressed in the APK, which SoundPool cannot read in place. */
    private fun copied(context: Context, asset: String, name: String): File = File(context.cacheDir, name).also { copy ->
        context.assets.open(asset).use { input -> copy.outputStream().use { input.copyTo(it) } }
    }

    /** The thinking sound, repeating until [stopThinking]; false when this panel cannot play it. */
    fun playThinking(): Boolean {
        val sound = thinkingSound
        thinkingStream = if (sound == 0) 0 else pool?.play(sound, 1f, 1f, 1, -1, 1f) ?: 0
        return thinkingStream != 0
    }

    fun stopThinking() {
        pool?.stop(thinkingStream)
        thinkingStream = 0
    }

    /** The panel has started listening for [wakeWordId]'s pipeline: chime, and ripple if the dashboard is showing. */
    fun cue(wakeWordId: String?, chimeEnabled: Boolean = true) {
        color = wakeWordId?.let { colors[it] } ?: DEFAULT_COLOR
        val sound = wakeSound
        if (chimeEnabled && sound != 0 && pool?.play(sound, 1f, 1f, 1, 0, 1f) != 0) {
            val start = System.nanoTime()
            // A little past the sound itself: the room carries it a moment longer than the file.
            chime = start..(start + wakeSoundNs + CHIME_TAIL_NS)
        }
        ripple?.invoke()
        conversation.begin()
    }
}
