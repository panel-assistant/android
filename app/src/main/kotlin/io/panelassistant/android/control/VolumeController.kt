package io.panelassistant.android.control

import android.content.Context
import android.media.AudioManager
import android.util.Log

/**
 * TTS/announce playback volume — the STREAM_MUSIC level, which is the stream [io.panelassistant.android.AudioPlayer] plays
 * on (USAGE_MEDIA). Exposed in HA as a 0–100% number so the panel's announce loudness is settable
 * and persists, independent of whatever the panel's media volume happened to be.
 */
class VolumeController(context: Context) {
    private val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val stream = AudioManager.STREAM_MUSIC

    fun getPercent(): Int {
        val max = am.getStreamMaxVolume(stream)
        return percentOf(am.getStreamVolume(stream), max)
    }

    /** @param showUi when true, flash the system volume slider for visual feedback (navbar taps;
     *  HA-driven changes leave it false so they don't pop the dialog on every adjustment). */
    fun setPercent(pct: Int, showUi: Boolean = false) {
        val max = am.getStreamMaxVolume(stream)
        val v = indexFor(pct, max)
        try {
            am.setStreamVolume(stream, v, if (showUi) AudioManager.FLAG_SHOW_UI else 0)
            Log.d(TAG, "volume -> $pct% (raw $v/$max)")
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot set volume (needs MODIFY_AUDIO_SETTINGS / not DND-restricted)", e)
        }
    }

    /**
     * Step the music volume one notch (for the navbar ± buttons), flashing the system slider.
     *
     * Uses [AudioManager.adjustStreamVolume] rather than a percent round-trip through [setPercent]: on a
     * panel whose stream reports a small max (e.g. 7 steps), converting current→percent→raw truncated
     * back to the *same* raw index, so the call was a no-op — the volume didn't move and the slider
     * never appeared. `adjustStreamVolume` always moves one real step **and** always shows the UI.
     */
    fun step(up: Boolean, showUi: Boolean = true) {
        val dir = if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER
        try {
            am.adjustStreamVolume(stream, dir, if (showUi) AudioManager.FLAG_SHOW_UI else 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot adjust volume (needs MODIFY_AUDIO_SETTINGS / not DND-restricted)", e)
        }
    }

    /** Whether the music stream is muted; the volume level is kept underneath. */
    fun isMuted(): Boolean = am.isStreamMute(stream)

    fun setMuted(muted: Boolean) {
        try {
            am.adjustStreamVolume(stream, if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, 0)
        } catch (e: SecurityException) {
            Log.w(TAG, "cannot mute (needs MODIFY_AUDIO_SETTINGS / not DND-restricted)", e)
        }
    }

    companion object {
        private const val TAG = "ha-paneld/volume"

        /**
         * The stream step nearest [pct], and the percent a step reads back as: both round, so a level read
         * from the panel and set again lands on the same step. Truncating moved a restored 33% from step 5
         * of 15 to step 4, which then read back as 26%.
         */
        internal fun indexFor(pct: Int, max: Int): Int = (pct.coerceIn(0, 100) * max + 50) / 100

        internal fun percentOf(index: Int, max: Int): Int = if (max <= 0) 0 else (index * 200 + max) / (2 * max)
    }
}
