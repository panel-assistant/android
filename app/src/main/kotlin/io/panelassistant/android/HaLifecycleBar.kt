package io.panelassistant.android

import android.animation.ValueAnimator
import android.content.Context
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.StringRes
import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.util.DashboardTheme

/**
 * How long this panel's dashboard has been disconnected from Home Assistant, or null while it is not, or
 * when the drop came before a restart's ready notice ([snap]) under [HaLifecycle.RESTART_RELOAD_MS] ago:
 * that restart explains it, and the dashboard is simply reloading after it.
 */
internal fun haDashboardLostMs(snap: HaLifecycle.Snapshot?, renderer: RendererAdmissionRuntime.Live?, nowMs: Long): Long? =
    renderer?.takeIf { !it.frontendConnected }?.frontendLostAtMs?.let { (nowMs - it).coerceAtLeast(0L) }
        ?.takeUnless { lost -> snap?.readyAgoMs?.let { lost >= it && it < HaLifecycle.RESTART_RELOAD_MS } == true }

/**
 * Select the notice shown over the dashboard from the current owners' observations.
 *
 * The reconnecting screen owns the relay buttons, including during a planned restart. Elsewhere
 * Panel Assistant's lifecycle notices come first. A panel without a live Panel Assistant session gets
 * none, so its own dashboard dropping is the last rule: past the offline grace it says it cannot reach
 * Home Assistant, and a notice arriving later replaces that with the restart card.
 */
internal fun haLifecycleNoticeState(
    snap: HaLifecycle.Snapshot?,
    renderer: RendererAdmissionRuntime.Live?,
    nowMs: Long = SystemClock.elapsedRealtime(),
): HaLifecycleState? = when {
    renderer?.phase == RendererPhase.RECONNECTING || renderer?.retryBehindCover == true -> null
    snap?.state == HaLifecycleState.SHUTTING_DOWN || snap?.state == HaLifecycleState.STARTING -> snap.state
    renderer?.phase == RendererPhase.AUTH_LATCHED -> null
    snap?.state == HaLifecycleState.CONNECTION_LOST && snap.offlineGraceRemainingMs > 0L -> null
    renderer?.record?.state == RendererAdmissionState.ADMITTED &&
        renderer.record.admittedOnCachedVersion && !renderer.frontendConnected -> HaLifecycleState.CONNECTION_LOST
    snap?.state == HaLifecycleState.CONNECTION_LOST && snap.offlineGraceRemainingMs <= 0L -> snap.state
    // The last step lasts while the dashboard reloads and ends the moment it reconnects: a connected
    // dashboard is usable, and a card still covering it would be Panel Assistant getting in the way.
    snap?.state == HaLifecycleState.BACK_ONLINE && renderer?.frontendConnected != true -> snap.state
    (haDashboardLostMs(snap, renderer, nowMs) ?: 0L) >= HaLifecycle.OFFLINE_GRACE_MS -> HaLifecycleState.CONNECTION_LOST
    else -> null
}

/** The three steps of a restart the card shows, in order. */
internal enum class HaRestartStep { STOPPING, STARTING, RELOADING }

/**
 * What the restart card shows, decided from lifecycle and dashboard observations.
 *
 * Pure and Android-free, so every state is assertable without inflating a view — unit-tested in
 * `HaLifecycleCardTest`. The view only turns this into words and pixels.
 *
 * @property step the current step, or null for an outage nothing explained (no track is shown)
 * @property fills each step's fill, out of [HA_LIFECYCLE_PROGRESS_MAX]
 * @property remainingMs time left to the measured usual time while stopping or starting; null when not
 *   measured, overdue, reloading or ready
 * @property overdueMs how far past the usual time; null unless overdue
 * @property usualMs the usual time this card counts with
 * @property restartedInMs once Home Assistant is ready and the dashboard is still catching up, how long
 *   this restart took
 * @property setUp how much of Home Assistant is set up, while the page hears it; words only, never the track
 * @property durations the usual time of each step, which the track is drawn to
 * @property offlineMs for an outage nothing explained, how long the dashboard has been disconnected, when known
 */
internal data class HaLifecycleCard(
    val step: HaRestartStep?,
    val fills: List<Int>,
    val remainingMs: Long?,
    val overdueMs: Long?,
    val usualMs: Long?,
    val restartedInMs: Long?,
    val offlineMs: Long? = null,
    val usable: Boolean = false,
    val startingIntegrations: List<String> = emptyList(),
    val setUp: IntegrationsSetUp? = null,
    val durations: List<Long>? = null,
)

internal const val HA_LIFECYCLE_PROGRESS_MAX = 10_000

/**
 * A step advances on evidence. Its fill uses this dashboard's own measured time for that step, else the
 * connected panels' median, else its own for another kind of restart. Home Assistant's own total comes
 * last, in equal steps: it runs until every integration is up, often minutes after the dashboard is back.
 * Never predict the next step or count down after the dashboard reconnects.
 */
internal fun haLifecycleCard(
    state: HaLifecycleState,
    snap: HaLifecycle.Snapshot?,
    dashboardConnected: Boolean = false,
    backOnlineWindowMs: Long = HaLifecycle.DEFAULT_BACK_ONLINE_WINDOW_MS,
    dashboardLostMs: Long? = null,
    restart: DashboardRestart? = null,
): HaLifecycleCard {
    val step = when (state) {
        HaLifecycleState.SHUTTING_DOWN -> if (restart?.reconnected == true) HaRestartStep.RELOADING else HaRestartStep.STOPPING
        HaLifecycleState.STARTING -> if (restart?.reconnected ?: dashboardConnected) HaRestartStep.RELOADING else HaRestartStep.STARTING
        HaLifecycleState.BACK_ONLINE -> HaRestartStep.RELOADING
        HaLifecycleState.CONNECTION_LOST, HaLifecycleState.NORMAL -> null
    }
    val ready = state == HaLifecycleState.BACK_ONLINE
    val usable = restart?.usableAtMs != null && dashboardConnected && !ready
    val durations = restart?.durations ?: snap?.usualPhasesMs ?: restart?.otherKind
        ?: snap?.expectedMs?.let { total -> listOf(total / 3, total / 3, total - total / 3 * 2) }
    val expected = durations?.sum()?.takeIf { it > 0L && snap?.elapsedMs != null }
    val elapsed = snap?.elapsedMs?.coerceAtLeast(0L)
    val measured = expected != null && elapsed != null
    val max = HA_LIFECYCLE_PROGRESS_MAX
    val overdue = measured && !ready && !usable && step != null && elapsed!! > expected!!
    val start = when (step) {
        HaRestartStep.STARTING -> snap?.stoppingMs
        HaRestartStep.RELOADING -> restart?.reconnectedMs
        else -> 0L
    }
    val fills = List(3) { i ->
        when {
            step == null -> 0
            ready || usable || overdue || i < step.ordinal -> max
            i > step.ordinal || start == null || elapsed == null || durations == null -> 0
            else -> {
                val usual = durations[i].coerceAtLeast(1)
                ((elapsed - start).coerceIn(0, usual) * max / usual).toInt()
            }
        }
    }
    val restartedIn = if (ready && elapsed != null) {
        val sinceBack = backOnlineWindowMs - (snap?.backOnlineRemainingMs ?: 0L).coerceIn(0L, backOnlineWindowMs)
        (elapsed - sinceBack).coerceAtLeast(0L)
    } else null
    val starting = restart?.starting.takeUnless { ready }
    return HaLifecycleCard(
        step = step,
        fills = fills,
        remainingMs = if (measured && !overdue && step != null && step != HaRestartStep.RELOADING) expected!! - elapsed!! else null,
        overdueMs = if (overdue) elapsed!! - expected!! else null,
        usualMs = expected,
        restartedInMs = restartedIn,
        offlineMs = dashboardLostMs.takeIf { step == null },
        usable = usable,
        // The page hears first, often a minute before Panel Assistant. One source at a time, never both.
        startingIntegrations = starting?.names ?: snap?.startingIntegrations.orEmpty(),
        setUp = starting?.setUp,
        durations = durations,
    )
}

/**
 * The card's secondary line, chosen from the card alone so every state is assertable without a view.
 * Past the usual time it says so in every step: a late reload that still read "Your dashboard is
 * reloading" under a "+4:40" clock looked frozen (production, 2026-10-09).
 */
@StringRes
internal fun haLifecycleDetail(card: HaLifecycleCard): Int = when {
    card.step == null -> if (card.offlineMs != null) R.string.ha_unreachable_retrying else R.string.ha_connection_trouble
    card.usable -> R.string.ha_dashboard_ready
    card.overdueMs != null -> R.string.ha_past_usual
    card.setUp != null -> R.string.ha_integrations_set_up
    card.step == HaRestartStep.RELOADING -> R.string.ha_reloading_detail
    card.remainingMs != null -> R.string.ha_until_dashboard
    else -> R.string.ha_not_measured
}

/** A countdown as minutes and seconds, rounded up so it never reads 0:00 while time remains. */
internal fun haLifecycleClock(ms: Long): String {
    val seconds = (ms.coerceAtLeast(0L) + 999L) / 1_000L
    return "%d:%02d".format(seconds / 60L, seconds % 60L)
}

/**
 * An exact duration, never rounded to a vaguer unit: whole seconds up to three minutes ("113 seconds"),
 * then minutes and seconds ("6 min 20 s"). "115 seconds" reads as a measurement where "about 2 min"
 * reads as a guess.
 */
internal data class HaExactDuration(val minutes: Long?, val seconds: Long)

internal fun haExactDuration(ms: Long): HaExactDuration {
    val seconds = (ms.coerceAtLeast(0L) + 500L) / 1_000L
    return if (seconds <= 180L) HaExactDuration(null, seconds) else HaExactDuration(seconds / 60L, seconds % 60L)
}

/**
 * The native, dashboard-independent Home Assistant restart notice: the [Notice] in its overlay form.
 *
 * It is a second child of the renderer's root frame, so the dashboard keeps rendering underneath and
 * nothing is destroyed to show it. It is NOT a system overlay: no `SYSTEM_ALERT_WINDOW` owner is added for
 * this.
 *
 * It stays up for as long as the outage imposed from OUTSIDE the panel lasts, because a transient notice
 * would clear while the dashboard was still frozen. It carries the Panel Assistant mark and name, not
 * Home Assistant's, because people took the old card for a Home Assistant feature.
 *
 * The step is carried by words, position and label weight, never by colour alone, so it reads the same to
 * colour-blind viewers.
 *
 * The caller owns removal. Every path that swaps or tears down the content view must call [detach], or
 * the card outlives its container.
 */
internal class HaLifecycleBar private constructor(
    private val notice: Notice,
    private val scroll: ScrollView,
    private val hero: TextView,
    private val sub: TextView,
    private val track: NoticeTrack,
    private val footer: TextView,
    private val tail: TextView,
    private val surface: DashboardSurface?,
    /** This card's own renderer state: its activity's, never a replacement's. */
    private val renderer: () -> RendererAdmissionRuntime.Live?,
    private val onVisibilityChanged: (Boolean) -> Unit,
) {
    private val view get() = notice.view
    private var segmentAnimator: ValueAnimator? = null
    private var shownStep: HaRestartStep? = null
    private var dashboardConnected = false
    private var restart: DashboardRestart? = null

    /** A connected page can outlive a home change. Read and write the same scope for one episode. */
    internal fun restartFor(
        snap: HaLifecycle.Snapshot,
        openHistory: () -> RestartHistory = { RestartHistory(view.context) },
    ): DashboardRestart {
        restart?.takeIf { it.episode == snap.episode }?.let { return it }
        val history = runCatching(openHistory).getOrNull()
        val reason = snap.reason.wireValue
        return DashboardRestart(
            snap.episode, history?.load(reason).orEmpty(), { sample -> history?.save(reason, sample) }, history?.any(),
        ).also { restart = it }
    }

    /**
     * The back-online step retires on read in the state machine, which pushes nothing when it lapses.
     * The view therefore re-reads on its own — but the canonical window runs on `elapsedRealtime`, which
     * keeps counting through deep sleep, while `postDelayed` runs on uptime, which does not. So firing is
     * only a WAKE-UP HINT: the runnable re-reads the canonical snapshot and the canonical clock alone
     * decides. It is always cancelled before rearming.
     */
    var visible = false
        private set
    private fun visibility(next: Boolean) {
        scroll.visibility = if (next) View.VISIBLE else View.GONE
        if (visible != next) {
            visible = next
            onVisibilityChanged(next)
        }
    }
    private val hide = Runnable { update(HaLifecycleRuntime.snapshot()) }

    /** Render current lifecycle intent and this dashboard's connection evidence. */
    fun update(snap: HaLifecycle.Snapshot?) {
        view.removeCallbacks(hide)
        val renderer = renderer()
        val now = SystemClock.elapsedRealtime()
        val state = haLifecycleNoticeState(snap, renderer, now)
        val dashboardLost = haDashboardLostMs(snap, renderer, now)
        dashboardConnected = renderer?.frontendConnected == true
        tail.visibility = View.GONE
        if (snap != null && (snap.state == HaLifecycleState.SHUTTING_DOWN || snap.state == HaLifecycleState.STARTING ||
                snap.state == HaLifecycleState.BACK_ONLINE)) {
            val progress = restartFor(snap)
            progress.observe(snap, dashboardConnected) { surface?.evaluate(it, null) }
            if (surface != null && dashboardConnected) {
                progress.readStarting(surface::evaluate)
                progress.check(snap, { result ->
                    surface.evaluate(progress.probe()) { value ->
                        if (value == "true" && restart === progress) {
                            surface.whenDrawable { if (restart === progress) result(true) }
                        }
                    }
                }, SystemClock::elapsedRealtime)
            }
        } else restart = null
        if (state == null || state == HaLifecycleState.NORMAL) {
            segmentAnimator?.cancel()
            shownStep = null
            visibility(false)
            // Wake when a grace runs out, since nothing else pushes then.
            listOfNotNull(snap?.offlineGraceRemainingMs, dashboardLost?.let { HaLifecycle.OFFLINE_GRACE_MS - it })
                .filter { it > 0L }.minOrNull()?.let { view.postDelayed(hide, it) }
            if (snap?.state == HaLifecycleState.BACK_ONLINE && restart?.usableAtMs == null) view.postDelayed(hide, TICK_MS)
            return
        }
        val card = haLifecycleCard(state, snap, dashboardConnected, dashboardLostMs = dashboardLost, restart = restart)
        val usableAt = restart?.usableAtMs
        if (card.usable && usableAt != null && now - usableAt >= READY_DISPLAY_MS) {
            segmentAnimator?.cancel()
            visibility(false)
            if (card.startingIntegrations.isNotEmpty()) {
                tail.text = startingText(card)
                tail.visibility = View.VISIBLE
            }
            view.postDelayed(hide, TICK_MS)
            return
        }
        render(card, state, snap)
        val appeared = !visible
        visibility(true)
        notice.announce(appeared)
        view.postDelayed(hide, TICK_MS)
    }

    private fun startingText(card: HaLifecycleCard) =
        view.context.getString(R.string.ha_still_starting, card.startingIntegrations.joinToString())

    private fun render(card: HaLifecycleCard, state: HaLifecycleState, snap: HaLifecycle.Snapshot?) {
        val context = view.context
        val stepWord = if (card.usable) context.getString(R.string.ha_step_ready) else when (card.step) {
            HaRestartStep.STOPPING -> context.getString(R.string.ha_step_stopping)
            HaRestartStep.STARTING -> context.getString(R.string.ha_step_starting)
            HaRestartStep.RELOADING -> context.getString(R.string.ha_step_reloading)
            null -> context.getString(if (card.offlineMs != null) R.string.ha_step_retrying else R.string.ha_step_offline)
        }
        notice.setPill(if (card.overdueMs != null) context.getString(R.string.ha_taking_longer) else stepWord)
        val clock = card.remainingMs?.let(::haLifecycleClock) ?: card.overdueMs?.let { "+" + haLifecycleClock(it) }
            ?: card.offlineMs?.let(::haLifecycleClock)
        notice.setHero(hero, clock ?: stepWord, word = clock == null)
        sub.text = context.getString(haLifecycleDetail(card), card.setUp?.done, card.setUp?.total)
        val reason = context.getString(when (snap?.reason ?: HaLifecycleReason.UNKNOWN) {
            HaLifecycleReason.RESTART -> R.string.ha_reason_restart
            HaLifecycleReason.HOST_REBOOT -> R.string.ha_reason_host_reboot
            HaLifecycleReason.CORE_UPDATE -> R.string.ha_reason_core_update
            HaLifecycleReason.UNKNOWN -> R.string.ha_reason_unknown
        })
        footer.text = when {
            card.step == null -> context.getString(R.string.dashboard_connection_advice)
            card.startingIntegrations.isNotEmpty() -> startingText(card)
            card.restartedInMs != null ->
                context.getString(R.string.ha_restarted_in, exact(card.restartedInMs))
            card.usualMs != null -> context.getString(R.string.ha_usually, reason, exact(card.usualMs))
            else -> reason
        }
        // INVISIBLE, never GONE: the card wraps its content, so a track or footer leaving would shrink it.
        footer.visibility = if (footer.text.isEmpty()) View.INVISIBLE else View.VISIBLE
        track.view.visibility = if (card.step == null) View.INVISIBLE else View.VISIBLE
        track.setDurations(card.durations)
        track.show(card.step?.ordinal)
        fill(card, state, snap)
    }

    private fun exact(ms: Long): String {
        val d = haExactDuration(ms)
        val context = view.context
        return if (d.minutes == null) context.getString(R.string.ha_exact_seconds, d.seconds.toInt())
        else context.getString(R.string.ha_exact_minutes_seconds, d.minutes.toInt(), d.seconds.toInt())
    }

    /**
     * The track animates linearly over one second toward where the snapshot clock will be at the next
     * update, so it moves continuously rather than in steps, and never back while the card stays up. A
     * freshly shown card starts at the snapshot's own position.
     */
    private fun fill(card: HaLifecycleCard, state: HaLifecycleState, snap: HaLifecycle.Snapshot?) {
        segmentAnimator?.cancel()
        val fresh = !visible || shownStep == null
        shownStep = card.step
        val segments = track.segments
        val start = segments.mapIndexed { i, bar -> if (fresh) card.fills[i] else maxOf(bar.progress, card.fills[i]) }
        val end = nextFills(card, state, snap).mapIndexed { i, next -> maxOf(next, start[i]) }
        segments.forEachIndexed { i, bar -> bar.progress = start[i] }
        segmentAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = TICK_MS
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                val f = animation.animatedValue as Float
                segments.forEachIndexed { i, bar -> bar.progress = start[i] + ((end[i] - start[i]) * f).toInt() }
            }
            start()
        }
    }

    /** Where the track will be one tick from now: the same rule, one second later. */
    private fun nextFills(card: HaLifecycleCard, state: HaLifecycleState, snap: HaLifecycle.Snapshot?): List<Int> {
        snap ?: return card.fills
        val ahead = snap.copy(
            elapsedMs = snap.elapsedMs?.plus(TICK_MS),
            backOnlineRemainingMs = (snap.backOnlineRemainingMs - TICK_MS).coerceAtLeast(0L),
        )
        val later = haLifecycleCard(state, ahead, dashboardConnected, restart = restart)
        return if (later.step == card.step) later.fills else card.fills
    }

    fun detach() {
        segmentAnimator?.cancel()
        view.removeCallbacks(hide)
        visibility(false)
        restart = null
        (tail.parent as? ViewGroup)?.removeView(tail)
        (scroll.parent as? ViewGroup)?.removeView(scroll)
    }

    companion object {
        private const val READY_DISPLAY_MS = HaLifecycle.DEFAULT_BACK_ONLINE_WINDOW_MS / 2
        private const val TICK_MS = 1_000L

        /** Attach a hidden card to [root], showing the state [renderer] reads. */
        fun attach(
            context: Context,
            root: ViewGroup,
            renderer: () -> RendererAdmissionRuntime.Live?,
            surface: DashboardSurface? = null,
            onVisibilityChanged: (Boolean) -> Unit = {},
        ): HaLifecycleBar {
            // Direct Boot: settings unreadable means the dark dashboard, and so the light card.
            val dashboardDark = runCatching {
                Config(context).run { DashboardTheme.forcedDark(dashboardThemeEffective) ?: dashboardThemeDark }
            }.getOrNull() ?: true
            // A reconnect can put the loading screen's own timer directly behind the countdown.
            val notice = Notice(context, dashboardDark, NoticeForm.OVERLAY, surfaceAlpha = 0xFF)
            // The hero's height is fixed at the countdown's, so switching between a countdown and the step in
            // words never resizes the card.
            val hero = notice.hero("").apply {
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                minHeight = notice.heroNumberHeightPx()
            }
            val sub = notice.line("").apply {
                maxLines = Int.MAX_VALUE
                ellipsize = null
            }
            val track = notice.track(
                listOf(R.string.ha_step_stopping, R.string.ha_step_starting, R.string.ha_step_reloading)
                    .map(context::getString),
                HA_LIFECYCLE_PROGRESS_MAX,
            )
            val footer = notice.footer("")
            notice.setBody(hero, sub, track.view, footer)
            val margin = notice.px(Notice.MARGIN)
            val scroll = ScrollView(context).apply {
                clipToPadding = false
                visibility = View.GONE
                setPadding(0, margin, 0, margin)
                addView(notice.view, FrameLayout.LayoutParams(notice.widthPx, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            }
            root.addView(
                scroll,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP),
            )
            val tail = notice.footer("").apply {
                visibility = View.GONE
                setBackgroundColor(noticeWithAlpha(notice.colours.surface, NOTICE_COMPACT_ALPHA))
                setPadding(margin, margin / 2, margin, margin / 2)
                maxLines = 2
            }
            root.addView(tail, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
            return HaLifecycleBar(notice, scroll, hero, sub, track, footer, tail, surface, renderer, onVisibilityChanged)
        }
    }
}
