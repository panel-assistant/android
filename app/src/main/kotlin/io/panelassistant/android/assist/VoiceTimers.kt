package io.panelassistant.android.assist

import android.content.Context
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import io.panelassistant.android.CompactNotice
import io.panelassistant.android.Config

/**
 * The Assist timers set on this panel, as Home Assistant last sent them. Home Assistant runs them, says when one
 * changes and rings the panel when one finishes; this only counts down to show how long is left.
 */
internal class VoiceTimers(private val now: () -> Long) {
    /** A running timer as sent: its [name], if it was given one, and the whole seconds left. */
    data class Timer(val name: String?, val secondsLeft: Long)

    /** What to show: the next timer to finish, how many more run, and when the text next changes. */
    data class Shown(val time: String, val name: String?, val more: Int, val nextMs: Long)

    private class Running(val name: String?, val endsAt: Long)

    @Volatile
    private var running: List<Running> = emptyList()

    /** Set by the dashboard while it is resumed. */
    @Volatile
    var changed: (() -> Unit)? = null

    /** Replace every timer with [timers], the ones running now. */
    fun set(timers: List<Timer>) {
        val at = now()
        running = timers.map { Running(it.name, at + it.secondsLeft * 1_000) }.sortedBy { it.endsAt }
        changed?.invoke()
    }

    /** The dashboard paused, perhaps still in view under another window: what it showed goes, as no change reaches it now. */
    fun rest() {
        val last = changed
        changed = null
        last?.invoke()
    }

    fun shown(): Shown? {
        val at = now()
        val left = running.filter { it.endsAt > at }
        val next = left.firstOrNull() ?: return null
        val seconds = (next.endsAt - at + 999) / 1_000
        return Shown(clock(seconds), next.name, left.size - 1, next.endsAt - at - (seconds - 1) * 1_000)
    }

    private fun clock(seconds: Long): String {
        val tail = "%d:%02d".format(java.util.Locale.ROOT, seconds / 60 % 60, seconds % 60)
        return if (seconds < 3_600) tail else "%d:%s".format(java.util.Locale.ROOT, seconds / 3_600, tail.padStart(5, '0'))
    }
}

/**
 * [VoiceTimers] as a small notice at the top of the dashboard, in the middle, where no other chip sits. Like the
 * microphone chip it never takes a touch, so the dashboard under it keeps working.
 */
internal class VoiceTimerChip private constructor(private val notice: CompactNotice, private val timers: VoiceTimers) {
    private val tick = Runnable { render() }

    fun render() {
        val chip = notice.view
        chip.removeCallbacks(tick)
        // An update already on its way as the dashboard paused shows nothing either.
        val shown = if (timers.changed == null) null else timers.shown()
        if (shown == null) {
            notice.hide()
            return
        }
        notice.show(if (shown.more == 0) shown.time else "${shown.time}  +${shown.more}", shown.name.orEmpty())
        chip.bringToFront()
        chip.postDelayed(tick, shown.nextMs)
    }

    companion object {
        private const val MARGIN_DP = 12

        fun attach(context: Context, decor: ViewGroup, timers: VoiceTimers): VoiceTimerChip {
            // Direct Boot: settings unreadable means the dark dashboard, and so the light chip.
            val dark = runCatching { Config(context).dashboardThemeDark }.getOrNull() ?: true
            val notice = CompactNotice(context, dark, inline = false, onDismiss = null)
            val margin = (MARGIN_DP * context.resources.displayMetrics.density).toInt()
            decor.addView(
                notice.view,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL,
                ).apply { setMargins(margin, margin, margin, margin) },
            )
            return VoiceTimerChip(notice, timers).also { notice.view.tag = it }
        }
    }
}
