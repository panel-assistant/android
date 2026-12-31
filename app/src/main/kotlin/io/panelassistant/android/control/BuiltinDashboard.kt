package io.panelassistant.android.control

import io.panelassistant.android.NetworkSettingsVisit

/**
 * Process-local access to the active service's single [RelayController] for the offline screen,
 * keeping one owner of relay hardware I/O with no Home Assistant session dependency.
 */
internal interface OfflineRelayAccess {
    /** Number of relays declared by the active profile (0 when the profile declares none). */
    val declaredCount: Int

    /** Read the live physical state of 1-based relay [n], or null when unreadable. */
    fun read(n: Int): Boolean?

    /** Switch 1-based relay [n] to [on]; returns whether the write ran. */
    fun set(n: Int, on: Boolean): Boolean
}

/**
 * Process-local foreground state of the built-in [io.panelassistant.android.DashboardActivity].
 *
 * The built-in renderer runs inside ha-paneld's own process, so — unlike a foreign dashboard app —
 * its liveness/foreground can be read directly from an activity lifecycle flag instead of probed with
 * root `pidof`/`dumpsys`. [SystemController.dashboardState] reads this for the `builtin` dashboard so
 * the watchdog + kiosk return-loop work with zero root and zero IPC. Pure Kotlin (no Android imports)
 * so the controller stays unit-testable.
 */
object BuiltinDashboard {
    // Activity lifetimes can overlap while Android replaces a task. Global renderer state therefore
    // belongs to the newest activity lease: a late onPause/onDestroy from its predecessor must not mark
    // the replacement background or clear its authentication warning.
    private var nextActivityOwner = 0L
    @Volatile private var activityOwner = 0L

    // Dashboards Android created from a HOME intent and still alive. It keeps those in the HOME task,
    // which only a HOME intent reaches. Counted at onCreate, before any configuration is read, so the
    // service's first start after an update already sees the one Android launched.
    private val homeTaskActivities = java.util.concurrent.atomic.AtomicInteger()

    val homeTaskActivityAlive: Boolean get() = homeTaskActivities.get() > 0

    fun homeTaskActivityCreated() {
        homeTaskActivities.incrementAndGet()
    }

    fun homeTaskActivityDestroyed() {
        homeTaskActivities.decrementAndGet()
    }

    @Volatile private var offlineRelays: OfflineRelayAccess? = null
    private val offlineRelaysListeners = java.util.concurrent.CopyOnWriteArraySet<(OfflineRelayAccess?) -> Unit>()

    internal fun setOfflineRelays(access: OfflineRelayAccess?) {
        offlineRelays = access
        offlineRelaysListeners.forEach { runCatching { it(access) } }
    }

    internal fun offlineRelays(): OfflineRelayAccess? = offlineRelays

    internal fun addOfflineRelaysListener(listener: (OfflineRelayAccess?) -> Unit) {
        offlineRelaysListeners += listener
    }

    internal fun removeOfflineRelaysListener(listener: (OfflineRelayAccess?) -> Unit) {
        offlineRelaysListeners -= listener
    }

    @Synchronized fun acquireActivityOwner(): Long {
        NetworkSettingsVisit.ended(activityOwner)
        val owner = ++nextActivityOwner
        activityOwner = owner
        authLatched = false
        pendingSettings = null
        backHandler = null
        snapshotCapture = null
        pageRunner = null
        filterGrantListener = null
        reconciler = null
        shownRoute = null
        return owner
    }

    private var filterGrantListener: (() -> Unit)? = null

    @Synchronized internal fun setFilterGrantListener(owner: Long, listener: () -> Unit) {
        if (ownsActivity(owner)) filterGrantListener = listener
    }

    internal fun onEntityFilterGrantChanged() {
        val listener = synchronized(this) { filterGrantListener }
        listener?.invoke()
    }

    private var reconciler: (() -> Unit)? = null

    @Synchronized internal fun setReconciler(owner: Long, reconcile: () -> Unit) {
        if (ownsActivity(owner)) reconciler = reconcile
    }

    /** Have the running dashboard compare its page with the configuration now. Unlike a launch it does not pause the
     *  activity, which ends a call. Does nothing while the renderer is crash-latched, as a launch would be refused. */
    internal fun reconcile(now: Long) {
        if (rendererLatched(now)) return
        synchronized(this) { reconciler }?.invoke()
    }

    @Synchronized fun ownsActivity(owner: Long): Boolean = owner != 0L && activityOwner == owner

    /** Whether a later activity holds the renderer: unlike `!ownsActivity`, false once the lease is released. */
    @Synchronized fun ownedByAnother(owner: Long): Boolean = activityOwner != 0L && activityOwner != owner

    @Synchronized fun setActivityForeground(owner: Long, value: Boolean) {
        if (activityOwner == owner) foreground = value
    }

    @Synchronized fun setActivityAuthLatched(owner: Long, value: Boolean) {
        if (activityOwner == owner) authLatched = value
    }

    /**
     * The effective dashboard theme policy baked into the live WebView, or null when no renderer
     * generation holds one. The Ambient theme compares its resolved policy against this, so a new
     * verdict rebuilds the dashboard only when the page on screen does not already carry it.
     */
    @Volatile var appliedThemeSignature: String? = null
        private set

    @Synchronized fun setAppliedThemeSignature(owner: Long, signature: String) {
        if (activityOwner == owner) appliedThemeSignature = signature
    }

    @Volatile private var pendingSettings: Set<String>? = null

    /**
     * The renderer settings (see [io.panelassistant.android.config.RendererApply]) whose current value the
     * dashboard on screen does not show yet: a key leaves the set once a load carrying its value has
     * connected. Empty when everything is shown; null when no built-in renderer is running. Cheap and
     * safe from any thread: the owning activity publishes it whenever it changes.
     */
    fun pendingRendererSettings(): Set<String>? = pendingSettings

    @Synchronized fun setPendingRendererSettings(owner: Long, pending: Set<String>) {
        if (activityOwner == owner) pendingSettings = pending
    }

    /** Admit a network settings visit only for the live owner, under the lock its release and replacement
     *  take, so neither can slip between the check and the start. Lock order: this, then the visit. */
    @Synchronized fun admitNetworkSettingsVisit(owner: Long): Boolean {
        if (!ownsActivity(owner)) return false
        NetworkSettingsVisit.begin(owner)
        return true
    }

    @Synchronized fun releaseActivityOwner(owner: Long) {
        if (activityOwner != owner) return
        NetworkSettingsVisit.ended(owner)
        activityOwner = 0L
        pendingSettings = null
        appliedThemeSignature = null
        authLatched = false
        foreground = false
        backHandler = null
        snapshotCapture = null
        pageRunner = null
        filterGrantListener = null
        reconciler = null
        shownRoute = null
    }

    @Volatile private var shownListener: (() -> Unit)? = null

    /** The state core re-reports what is on screen when this fires, on another page or on coming to or leaving the
     *  front; it must not block. */
    fun setShownListener(l: (() -> Unit)?) { shownListener = l }

    /** The path of the Home Assistant page the dashboard shows ([io.panelassistant.android.util.DashboardPath.shareable]);
     *  null when no dashboard runs, or what it shows is not one that may be reported. */
    @Volatile var shownRoute: String? = null
        private set(value) {
            val changed = field != value
            field = value
            if (changed) shownListener?.invoke()
        }

    @Synchronized fun setShownRoute(owner: Long, route: String?) {
        if (activityOwner == owner) shownRoute = route
    }

    // The owning dashboard's Back: true when it went to its previous page, false when it has none.
    @Volatile private var backHandler: (() -> Boolean)? = null

    @Synchronized fun setBackHandler(owner: Long, h: () -> Boolean) { if (activityOwner == owner) backHandler = h }

    /** Back on the dashboard, or null when no dashboard owns the renderer. Not on the main thread. */
    fun back(): Boolean? = backHandler?.invoke()

    // The owning dashboard's in-app PixelCopy window snapshot handler (API 26+ rootless fallback).
    private var snapshotCapture: ((Long) -> ByteArray?)? = null

    @Synchronized fun setSnapshotCapture(owner: Long, capture: ((Long) -> ByteArray?)?) {
        if (activityOwner == owner) snapshotCapture = capture
    }

    @Synchronized fun hasSnapshotCapture(): Boolean = snapshotCapture != null

    /** Capture the live foreground dashboard window as PNG within [timeoutMs], or null. Off-main only. */
    fun captureSnapshot(timeoutMs: Long): ByteArray? {
        val capture = synchronized(this) { if (foreground) snapshotCapture else null } ?: return null
        return capture(timeoutMs)
    }

    private var pageRunner: ((String) -> Boolean)? = null

    @Synchronized fun setPageRunner(owner: Long, run: (String) -> Boolean) {
        if (activityOwner == owner) pageRunner = run
    }

    /** Run [script] in the page the dashboard shows now; false when no dashboard is on the screen. */
    fun runInPage(script: String): Boolean {
        val run = synchronized(this) { if (foreground) pageRunner else null } ?: return false
        return run(script)
    }

    /** Run [block] through [post] and wait up to [timeoutMs]; null when it did not start in time, and then it never
     *  runs, so a stalled main thread cannot report failure and act later. */
    internal fun <T> callWithin(post: (Runnable) -> Unit, timeoutMs: Long, block: () -> T): T? {
        val claimed = java.util.concurrent.atomic.AtomicBoolean()
        val done = java.util.concurrent.CountDownLatch(1)
        var result: T? = null
        post(Runnable { if (claimed.compareAndSet(false, true)) { result = block(); done.countDown() } })
        if (done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return result
        if (claimed.compareAndSet(false, true)) return null // abandoned before it started
        done.await() // already running: its result is the outcome
        return result
    }

    /** How many history steps back the previous page is, from [current] in [urls]; null with none. An idle
     *  return replaces the entry with the page it already shows, so equal neighbours are one page. */
    internal fun previousPageSteps(urls: List<String>, current: Int): Int? =
        (current - 1 downTo 0).firstOrNull { urls[it] != urls.getOrNull(current) }?.let { current - it }

    // --- foreground state + change fan-out (navbar overlay-strip suppression) ---
    //
    // While the built-in renderer is foreground, [NavbarController] must NOT arm its full-width bottom
    // overlay strip (which consumes every touch in its 48dp band) — the renderer detects the
    // swipe-reveal gesture in-activity instead (zero-latency taps, no root). The controller registers
    // here to learn foreground changes; the fan-out fires on CHANGE only (all writers are main-thread
    // lifecycle callbacks, so the read-modify-write is safe without extra locking).
    @Volatile private var foregroundListener: ((Boolean) -> Unit)? = null

    /** [NavbarController] registers its strip suppress/re-arm handler here. */
    fun setForegroundListener(l: ((Boolean) -> Unit)?) { foregroundListener = l }

    /** True while DashboardActivity is resumed (foreground). Set from its onResume/onPause. */
    @Volatile var foreground = false
        private set(value) {
            val changed = field != value
            field = value
            if (changed) foregroundListener?.invoke(value)
            if (changed) shownListener?.invoke()
            if (changed && value) foregroundGainedListener?.invoke()
        }

    // A second, independent subscriber: the Ambient theme re-checks the page's baked scheme each time
    // the dashboard returns to the front, because a verdict reached while it was paused (screen off,
    // another app on top) had nothing in front to rebuild. Kept apart from [foregroundListener] so
    // neither owner can displace the other.
    @Volatile private var foregroundGainedListener: (() -> Unit)? = null

    fun setForegroundGainedListener(l: (() -> Unit)?) { foregroundGainedListener = l }

    // --- navbar swipe-reveal handoff ---
    //
    // Non-null exactly while navbar mode is "Swipe reveal" (set/cleared by [NavbarController.apply]), so
    // the renderer's edge detector arms only when a reveal can actually happen — never steals a scroll
    // gesture for a no-op. The renderer's `DashboardGestureFrame` reads [navbarSwipeEnabled] at each DOWN and
    // calls [requestNavbarReveal] on a qualifying edge-swipe.
    @Volatile private var navbarReveal: ((accessible: Boolean) -> Unit)? = null

    /** [NavbarController.apply] publishes its reveal trigger here for "Swipe reveal" mode, null otherwise. */
    fun setNavbarRevealHandler(h: ((accessible: Boolean) -> Unit)?) { navbarReveal = h }

    /** True while a bottom-edge swipe should reveal the soft navbar (i.e. navbar mode is "Swipe reveal"). */
    val navbarSwipeEnabled: Boolean get() = navbarReveal != null

    /** Fired by the renderer's `DashboardGestureFrame` when a bottom-edge swipe qualifies; no-op if unset.
     *  [accessible]: asked for by a switch or screen reader, so the bar stays longer. */
    fun requestNavbarReveal(accessible: Boolean = false) { navbarReveal?.invoke(accessible) }

    /** The dashboard path the renderer should show — set by a `navigate` command, then the
     *  renderer is (re)launched and reads this on load. Null = fall back to the configured home
     *  dashboard. Lets `navigate` drive the built-in WebView the way a deep link drives the Companion. */
    var navPath: String?
        get() = pendingNavPath.get().path
        set(value) = pendingNavPath.set(NavSlot(value))

    /** One write to [navPath]. Every write, a clear included, installs a new holder, so a hand-back can tell
     *  that nothing has touched the slot since its take. */
    private class NavSlot(val path: String?)
    private val pendingNavPath = java.util.concurrent.atomic.AtomicReference(NavSlot(null))

    /** A target taken by [takeNavPath], with the empty holder the take left behind. */
    class NavTake internal constructor(val path: String?, internal val left: Any)

    /** Consume-once read of [navPath]: a navigate is a one-shot target, not a standing state — without
     *  this, one navigate becomes the permanent reload target of every later crash rebuild and
     *  interstitial recovery (which should return to the configured home instead). One atomic take, so a
     *  navigation published by the command worker at the same moment is either taken or left, never lost. */
    fun consumeNavPath(): String? = pendingNavPath.getAndSet(NavSlot(null)).path

    /** [consumeNavPath] for a consumer that may have to hand the target back with [handBackNavPath]. */
    fun takeNavPath(): NavTake {
        val left = NavSlot(null)
        return NavTake(pendingNavPath.getAndSet(left).path, left)
    }

    /** Puts back a target a consumer took but cannot show yet, only while nothing has written the slot since the
     *  take: a newer navigation stays in its place, and a reload's clear stays cleared. */
    fun handBackNavPath(take: NavTake) {
        val path = take.path ?: return
        pendingNavPath.compareAndSet(take.left as NavSlot, NavSlot(path))
    }

    // A singleTask relaunch reaching the live renderer can mean two different things: "reload the page"
    // (an explicit reload command / changed credentials) or merely "come to the foreground" (the kiosk /
    // watchdog return loops). The launch travels through `am start`, which can't carry that distinction
    // reliably — instead reload requesters set this in-process flag just before launching, and the
    // renderer's onNewIntent consumes it. Absent flag + healthy page = foreground only, so a kiosk
    // snap-back no longer blanks the dashboard with a full reload. A load that chose its page from the pending
    // commands (the intent's own load, a cold start or rebuild) also satisfies the requests it saw
    // (recordLoadStart); a refresh of the page already shown (low memory, pull-to-refresh, the watchdog)
    // satisfies none, so a newer reload still reaches home through its own intent.
    @Volatile private var reloadRequested = false
    /** Counts accepted reload requests, so a load satisfies only the requests it saw when it chose its page. */
    @Volatile private var reloadRequests = 0L

    @Volatile private var reloadReason = ""

    // The Overview's Dashboard button asks for a reload the page may answer by going home over the bus: the
    // activity, which alone knows whether its page is connected, decides. It keeps the frontend, its websocket and
    // its camera streams, where a reload took 4 s to cards and up to 10 s to cameras on a test panel (2026-12-18).
    // It shares the reload slot, so every load or rebuild that satisfies a reload satisfies it too.
    @Volatile private var reloadMayGoHome = false

    /** Deliberate user retry: atomically restore the renderer budget and make the next intent reload.
     *  [reason] is shown natively on the panel before the reset (maintainer rule: every deliberate
     *  dashboard restart announces itself, or on-purpose resets read as crashes and the built-in
     *  renderer earns a reputation for unreliability one report at a time). */
    @Synchronized
    fun requestExplicitReload(reason: String = "", homeOverBus: Boolean = false) {
        // A press never softens a pending full reload or replaces its explanation.
        reloadMayGoHome = homeOverBus && (!reloadRequested || reloadMayGoHome)
        rendererLatchedUntil = 0L
        rebuilds = 0
        rebuildWindowStart = 0L
        reloadRequested = true
        reloadRequests += 1
        if (!homeOverBus || reloadMayGoHome) reloadReason = reason
    }

    /** How many reload requests have been accepted so far; a caller choosing a page reads it first. */
    fun reloadRequests(): Long = reloadRequests

    /** For [recordLoadStart]: a load that refreshes the page already shown and satisfies no reload request. */
    const val NO_RELOADS_SATISFIED = -1L

    @Synchronized fun consumeReloadRequest(): Boolean = takeReloadRequest() != null

    /** One read of the pending reload: null when none, true when a connected page may go home over the bus
     *  instead, false for a full reload. */
    @Synchronized fun takeReloadRequest(): Boolean? =
        if (!reloadRequested) null else reloadMayGoHome.also { reloadRequested = false; reloadMayGoHome = false }

    @Synchronized fun consumeReloadReason(): String = reloadReason.also { reloadReason = "" }

    /** A full renderer rebuild already satisfies any pending reload request. Consume it with its reason,
     *  or the next plain bring-to-foreground reloads the fresh page again and announces a second restart. */
    @Synchronized fun consumeSupersededReload(): String {
        reloadRequested = false
        reloadMayGoHome = false
        return consumeReloadReason()
    }

    /** Reload reason the entity-filter learner passes when a learned set changes. */
    const val LEARNING_RELOAD_REASON = "applying the entity filter"

    /** Process-global, like the rebuild budget below: a recreated renderer keeps the learning window. */
    val restartAnnouncements = DeliberateRestartAnnouncements(learningWindowMs = 10L * 60_000)

    // --- renderer crash-loop budget + latch (process-global, NOT per-activity-instance) ---
    //
    // The budget must outlive the activity: a crash fallback finishes the activity, the kiosk/watchdog
    // return loop relaunches a fresh instance, and a per-instance counter resets — an infinite
    // fallback/relaunch churn with no backoff. Held here so every instance shares one budget, and when
    // it's exhausted the renderer LATCHES: [SystemController.dashboardState] reports DEAD so automatic
    // recovery loops stand down, and startBuiltin refuses automatic relaunches until the latch expires.
    // Health reads this latch directly rather than feeding it through the foreign-app crash budget. An
    // explicit reload (Home Assistant/`:8888`/navbar) clears the latch —
    // deliberate user action is always honoured. Time params are caller-supplied elapsed-realtime
    // millis so this object stays pure Kotlin (JVM-unit-testable).
    private var rebuilds = 0
    private var rebuildWindowStart = 0L
    @Volatile private var rendererLatchedUntil = 0L

    /** Spend one renderer (re)build from the budget; false = budget exhausted, latch engaged. */
    @Synchronized fun consumeRebuildBudget(now: Long): Boolean {
        if (now - rebuildWindowStart > REBUILD_WINDOW_MS) { rebuildWindowStart = now; rebuilds = 0 }
        if (++rebuilds <= MAX_REBUILDS) return true
        rendererLatchedUntil = now + RENDERER_LATCH_MS
        return false
    }

    /** True while automatic relaunches are suppressed after a crash-loop (latch not yet expired). */
    fun rendererLatched(now: Long): Boolean = now < rendererLatchedUntil

    /** Clear the crash-loop latch + budget — called on an explicit reload (deliberate retry consent). */
    @Synchronized fun clearRendererLatch() { rendererLatchedUntil = 0L; rebuilds = 0; rebuildWindowStart = 0L }

    const val MAX_REBUILDS = 3
    const val REBUILD_WINDOW_MS = 60_000L
    const val RENDERER_LATCH_MS = 10 * 60_000L      // one 3-attempt burst per 10 min, not per 1.2s poll

    // --- built-in renderer responsiveness self-measurement (time-to-interactive + reload churn) ---
    //
    // The built-in and Companion renderers share the same system WebView engine, so raw paint speed is
    // identical — a real responsiveness difference comes from event-processing headroom and host-app
    // footprint, not rendering. These two cheap in-process measurements let a user read a before/after
    // number when they switch renderers (surfaced on `/api/v1/perf`), and let traditional (non-firehose-
    // stripped) setups produce their own evidence.
    //
    // Time-to-interactive = the gap from a page load STARTING (DashboardRendererPacer.loadStarted) to the
    // frontend reporting `connection-status: connected` (onConnectionStatus) — the app's own "websocket
    // up, cards rendering" signal, the closest analog to the Companion's connected state. The COLD number
    // is launch → first-connected (the meaningful renderer-comparison figure, measured from the FIRST
    // load-start since process start so a failed-then-retried initial load still counts full launch time);
    // navigate / reload / crash-rebuild loads are WARM. Times are caller-supplied elapsed-realtime millis
    // so this stays pure Kotlin (JVM-unit-testable); a non-positive or absurd gap is dropped.
    private const val TTI_RING = 10
    private const val TTI_MAX_MS = 120_000L         // a gap beyond 2 min is a watchdog/stall artefact, not a load
    private var firstLoadStartAt = -1L              // first load-start since process start (drives the cold number)
    private var lastLoadStartAt = -1L               // most-recent load-start (drives warm navigate/reload TTIs)
    private var coldTtiMs = -1L                      // launch → first-connected (ms); -1 until captured
    private var coldCaptured = false
    private val warmTti = ArrayDeque<Long>()        // recent WARM durations (ms), newest last, capped at TTI_RING

    /** Record a page load STARTING. The first call since process start pins the cold-load origin. Main-thread.
     *  A load that chose its page (the intent's own load, a cold start or rebuild) satisfies the reload requests
     *  up to [satisfiesReloadsUpTo], read before that choice; a later request, and every request when a refresh
     *  of the page already shown starts, stays pending for its own relaunch. */
    @Synchronized fun recordLoadStart(nowMs: Long, satisfiesReloadsUpTo: Long = NO_RELOADS_SATISFIED) {
        if (firstLoadStartAt < 0) firstLoadStartAt = nowMs
        lastLoadStartAt = nowMs
        if (reloadRequests <= satisfiesReloadsUpTo) consumeSupersededReload()
    }

    /** Record the frontend reaching `connected`. The first connect since process start closes the cold
     *  window (diffed against the launch origin); later connects are warm (diffed against the pending
     *  load-start, consumed so a duplicate `connected` can't double-count). Out-of-range gaps are dropped. */
    @Synchronized fun recordConnected(nowMs: Long, routeEpoch: Long = NO_ROUTE_EPOCH) {
        // Setup's proof that a dashboard actually rendered. Home Assistant's own frontend reporting
        // `connected` means the WebView was built, its bundle executed and its websocket authenticated —
        // the strongest evidence available without inspecting pixels. It is NOT proof that a Lovelace card
        // painted (a broken dashboard config could still show an error view), so callers must describe it
        // as "Home Assistant is rendering in the panel", not "your dashboard looks right".
        // Recorded unconditionally, ahead of the TTI bookkeeping below, which deliberately drops bare
        // reconnects that have no pending load to diff against.
        frontendEverConnected = true
        lastFrontendConnectedAtMs = nowMs
        frontendConnectedRouteEpoch = routeEpoch
        if (!coldCaptured && firstLoadStartAt >= 0) {
            coldCaptured = true
            lastLoadStartAt = -1                     // the cold load is consumed — a later bare reconnect (no
            val d = nowMs - firstLoadStartAt         // fresh load) must not diff against the stale launch stamp
            if (d in 1..TTI_MAX_MS) coldTtiMs = d
            return                                   // the cold-closing connect is not also a warm sample
        }
        val start = lastLoadStartAt
        if (start < 0) return                        // no pending fresh load (bare reconnect) → ignore
        lastLoadStartAt = -1
        val d = nowMs - start
        if (d in 1..TTI_MAX_MS) { warmTti.addLast(d); while (warmTti.size > TTI_RING) warmTti.removeFirst() }
    }

    // Involuntary renderer reload/rebuild churn — a proxy for the heap-ceiling/OOM kills that force a
    // reload (the footprint pressure a leaner host relieves). Distinct from the crash-loop budget above
    // (which resets every 60s): this is a monotonic lifetime count plus a 24h rolling window, so `:8888`
    // can show "renderer reloads (24h)". Only INVOLUNTARY reloads count (crash rebuild, handshake-watchdog
    // reload) — an explicit navigate / user reload is not churn. Stamps are elapsed-realtime millis; the
    // ring is pruned on write and on read, and size-capped so a pathological loop can't grow it unbounded.
    private const val RELOAD_WINDOW_MS = 24 * 60 * 60_000L
    private const val RELOAD_STAMP_CAP = 1000
    private val reloadStamps = ArrayDeque<Long>()
    private var reloadsTotal = 0L

    private fun pruneReloads(nowMs: Long) {
        val cutoff = nowMs - RELOAD_WINDOW_MS
        while (reloadStamps.isNotEmpty() && reloadStamps.first() < cutoff) reloadStamps.removeFirst()
    }

    /** Record one INVOLUNTARY renderer reload/rebuild (crash rebuild or handshake-watchdog reload). */
    @Synchronized fun recordRendererReload(nowMs: Long) {
        reloadsTotal++
        reloadStamps.addLast(nowMs)
        pruneReloads(nowMs)
        while (reloadStamps.size > RELOAD_STAMP_CAP) reloadStamps.removeFirst()
    }

    /** Involuntary reloads in the last 24h (prunes first so a long-idle panel doesn't over-report). */
    @Synchronized fun reloads24h(nowMs: Long): Int { pruneReloads(nowMs); return reloadStamps.size }

    /** Responsiveness snapshot for `/api/v1/perf`. -1 fields = not yet captured. Pure (caller supplies now). */
    data class RendererPerf(val coldTtiMs: Long, val warmTtiMedianMs: Long, val reloads24h: Int)

    @Synchronized fun rendererPerf(nowMs: Long): RendererPerf {
        val warmMedian = if (warmTti.isEmpty()) -1L else warmTti.sorted().let { it[it.size / 2] }
        return RendererPerf(coldTtiMs, warmMedian, reloads24h(nowMs))
    }

    /** Clear all responsiveness-measurement state. Real code never needs this (process-global is correct);
     *  it exists so unit tests sharing the JVM can isolate, matching the other reset seams here. */
    @Synchronized fun resetRendererPerf() {
        firstLoadStartAt = -1L; lastLoadStartAt = -1L; coldTtiMs = -1L; coldCaptured = false
        warmTti.clear(); reloadStamps.clear(); reloadsTotal = 0L
        frontendEverConnected = false; lastFrontendConnectedAtMs = -1L; frontendConnectedRouteEpoch = NO_ROUTE_EPOCH
    }

    @Synchronized internal fun invalidateSetupRenderProof() {
        frontendEverConnected = false
        lastFrontendConnectedAtMs = -1L
        frontendConnectedRouteEpoch = NO_ROUTE_EPOCH
    }

    /**
     * Whether Home Assistant's frontend has ever reported itself connected inside the panel's WebView —
     * setup's evidence that the built-in renderer genuinely reached a dashboard rather than merely being
     * configured to. Process-global and deliberately not persisted: a fresh process must re-earn it, and
     * setup binds it to a configuration fingerprint so a moved Home Assistant URL or revoked token voids it.
     */
    @Volatile var frontendEverConnected = false
        private set

    /** When [frontendEverConnected] was last set, or -1. */
    @Volatile var lastFrontendConnectedAtMs = -1L
        private set

    /**
     * The Home Assistant route epoch of the page that last connected, or [NO_ROUTE_EPOCH]. Every committed
     * change of address, account or client moves the epoch, so setup counts the connection as proof only while
     * the epoch is still the configured one: a page that connected to the previous Home Assistant proves nothing
     * about the new one.
     */
    @Volatile var frontendConnectedRouteEpoch = NO_ROUTE_EPOCH
        private set

    /** No route epoch: never equal to a configured one, which starts at 0. */
    const val NO_ROUTE_EPOCH = -1L

    // Screen-state fan-out to the live renderer. A 24/7 dashboard WebView keeps churning CPU (websocket
    // state, animations, JS timers) behind a dark screen, so when the panel screen goes off/on we tell
    // the renderer to pause/resume the WebView. The activity registers a listener (and must marshal to
    // the UI thread itself); [ScreenController] pokes it. Pure Kotlin so the controller stays testable.
    @Volatile private var screenListener: ((Boolean) -> Unit)? = null

    /** Renderer registers its pause/resume handler here. */
    fun setScreenListener(l: ((Boolean) -> Unit)?) { screenListener = l }

    /** Clear the listener only if it's still [l] — so a destroyed old activity instance can't wipe a
     *  newer instance's registration when their lifecycles overlap. */
    fun clearScreenListener(l: (Boolean) -> Unit) { if (screenListener === l) screenListener = null }

    /** Last screen state pushed by [ScreenController] — read by a renderer CREATED while the panel is
     *  dark (a watchdog/kiosk relaunch at night), which would otherwise assume the screen is on, arm the
     *  handshake watchdog, and never freeze until the next real screen transition. Defaults awake (no
     *  transition seen since process start = panel presumed on). */
    @Volatile var screenAwakeNow = true
        private set

    /** [ScreenController] calls this from sleep()/wake(); no-op when no renderer is listening. */
    fun onScreenAwake(awake: Boolean) { screenAwakeNow = awake; screenListener?.invoke(awake) }

    /** True while a screen-off route that waits for Android's own screen timeout needs the renderer to
     *  stop holding the screen on (`FLAG_KEEP_SCREEN_ON`). Separate from [screenAwakeNow] on purpose: the
     *  renderer must keep running until Android has actually gone noninteractive, because a timeout that
     *  never fires degrades to a visible dim, and a frozen renderer on a lit screen looks alive but is not. */
    @Volatile var keepScreenOnReleased = false
        private set
    @Volatile private var keepScreenOnListener: (() -> Unit)? = null

    fun setKeepScreenOnListener(l: (() -> Unit)?) { keepScreenOnListener = l }
    fun clearKeepScreenOnListener(l: () -> Unit) { if (keepScreenOnListener === l) keepScreenOnListener = null }

    private val touches = java.util.concurrent.atomic.AtomicLong()

    /** Touches the renderer has seen, for [ScreenController] to tell a person at the panel from a
     *  screen timeout that did not take. Only the count changes; nothing about the touch is kept. */
    val touchCount: Long get() = touches.get()

    fun noteTouch() { touches.incrementAndGet() }

    /** [ScreenController] calls this around a screen-timeout off; the renderer re-applies its policy. */
    fun releaseKeepScreenOn(released: Boolean) {
        if (keepScreenOnReleased == released) return
        keepScreenOnReleased = released
        keepScreenOnListener?.invoke()
    }

    /** While released, have the renderer drop any keep-screen-on taken since (the WebView can take a
     *  view-level one for media playback at any time). A no-op when not released. */
    fun reassertKeepScreenOnRelease() {
        if (keepScreenOnReleased) keepScreenOnListener?.invoke()
    }

    /** True while the renderer is latched on "HA rejected our login settings" (terminal refresh response /
     *  repeated auth-invalid). Read by the `:8888` health warnings so the failure is visible off-panel;
     *  cleared when a reload/navigate arrives or the frontend connects. */
    @Volatile var authLatched = false
        private set

    // Home Assistant lifecycle fan-out to the live renderer.
    //
    // The poke carries NO state on purpose. A cached copy of the state, its source or a timestamp here
    // would each need its own invalidation rule — a copy is how a recovery notice gets resurrected by a
    // renderer rebuilt after it expired, and how delivery races itself between commit and callback. A
    // payload-free poke cannot go stale and cannot arrive out of order: the renderer reads the one
    // source of truth when it is told something changed.
    //
    // Registration is lock-serialized because activity and service lifetimes overlap: an identity check
    // followed by a clear is two steps, and a successor registering between them would be wiped by its
    // predecessor. The listener is INVOKED outside the lock — it marshals into an activity, and calling
    // foreign code under a lock invites a re-entrant deadlock.
    private val haLifecycleListenerLock = Any()
    private var haLifecycleListener: (() -> Unit)? = null

    /** Renderer registers its "re-read and redraw" handler here (and marshals to the UI thread itself). */
    internal fun setHaLifecycleListener(l: (() -> Unit)?) {
        synchronized(haLifecycleListenerLock) { haLifecycleListener = l }
    }

    /** Clear only if still [l], so a destroyed activity cannot wipe a newer instance's registration. */
    internal fun clearHaLifecycleListener(l: () -> Unit) {
        synchronized(haLifecycleListenerLock) {
            if (haLifecycleListener === l) haLifecycleListener = null
        }
    }

    /**
     * The service calls this when the lifecycle state OR the network-path verdict changed; no-op when
     * no renderer is listening. One poke for both because the renderer re-reads both holders on it,
     * and a second listener would be a second registration, clearing and ordering contract to keep.
     */
    internal fun onHaLifecycleChanged() {
        val listener = synchronized(haLifecycleListenerLock) { haLifecycleListener }
        listener?.invoke()
    }
}
