package io.panelassistant.android

import android.os.Handler
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.EntityLearningRuntime
import io.panelassistant.android.dashboard.HomeDashboardLaunchCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Which dashboard is home, and whether the page should be on it: the path remembered from the last launch or
 * shown before a change, Home Assistant's live answer that confirms or replaces it, who moved the page last,
 * and the idle return.
 *
 * A page opens on the remembered home at once and the answer lands behind it. The answer moves the page only
 * while nobody has taken the page elsewhere since, so a navigation that chooses a page, made by the app or
 * seen in the page, is told here. Main thread only, but for the check that an answer is still wanted.
 */
internal class DashboardHome(
    private val main: Handler,
    private val scope: CoroutineScope,
    private val page: DashboardPage,
    private val screens: DashboardStatusScreens,
    private val bridge: DashboardFrontendBridge,
    private val retry: AdmissionRetryPolicy,
    private val host: Host,
    private val readConfig: () -> Config,
    private val screenAwake: () -> Boolean,
    /** Asks Home Assistant for the home dashboard; a JVM test answers instead. */
    private val ask: AskForHomeDashboard = EntityLearningRuntime::resolveHomeDashboard,
) {
    interface Host {
        /** Build a page that opens on [path]. */
        fun build(config: Config, path: String)

        /** Load the home held now afresh in the page on screen. */
        fun loadAfresh()
        fun block(@StringRes title: Int, @StringRes detail: Int, outcome: AdmissionOutcome)

        /** Home Assistant has named the home dashboard: what shows or reports it reads it again. */
        fun homeKnown(config: Config)
    }

    private var job: Job? = null
    private var checkingOwner: HomeDashboardResolutionOwner? = null
    private var resolution: OwnedHomeDashboardResolution? = null
    private val attempts = HomeDashboardResolutionAttemptGate()

    // Deliberate-navigation generation (see [pageChosen]) and the generation at which the provisional
    // cached page was chosen; correction applies only while they still match.
    private var navigationEpoch = 0L
    private var provisionalEpoch: Long? = null

    // Full dashboard route the app itself last aimed the page at. Frontend-observed navigation away
    // from it is the user moving, and outranks a pending cache correction.
    private var aimedRoute: String? = null

    // Idle return-to-home: after N minutes with no touch (configurable, 0 = off), navigate the frontend
    // back to the home dashboard via the bus — cheaper than a reload, bounds history growth from casual
    // navigation, and snaps a wandering kiosk back where it belongs.
    private var lastTouchAt = 0L
    private val idleCheck = Runnable { onIdleCheck() }
    private val idleUnresolvedNotice = DashboardIdleReturnPolicy.UnresolvedNotice()
    private val idleReturnLatch = DashboardIdleReturnPolicy.ReturnLatch()

    /** What is held for the credential and home dashboard configured now. */
    fun held(config: Config): OwnedHomeDashboardResolution? = resolution?.takeIf { it.owner == config.homeDashboardOwner() }

    fun path(config: Config): String? = ownedHomeDashboardPath(resolution, config.homeDashboardOwner())

    /** The home last held, whoever it was for. */
    val lastPath: String? get() = resolution?.resolution?.path

    /** Whom the home is held or being looked up for. */
    val owner: HomeDashboardResolutionOwner? get() = resolution?.owner ?: checkingOwner
    val asking: Boolean get() = checkingOwner != null

    /** A home is held that Home Assistant has yet to confirm. */
    val provisional: Boolean get() = resolution?.confirmed == false

    /** The home held for the present owner goes back to provisional, so the next [resolve] asks for it live.
     *  False when there is none. */
    fun demote(config: Config): Boolean {
        val known = held(config)?.takeIf { it.resolution.path != null } ?: return false
        resolution = known.copy(confirmed = false)
        return true
    }

    fun invalidate(resetRetry: Boolean = true) {
        job?.cancel()
        job = null
        checkingOwner = null
        resolution = null
        provisionalEpoch = null
        attempts.invalidate()
        if (resetRetry) retry.reset()
    }

    /** The activity is being destroyed: no answer still in flight is taken. */
    fun close() = attempts.invalidate()

    /**
     * The home dashboard changed under a connected page that shows [shown]: resolve the new one behind it, as
     * watchdog recovery does. The page stays until the answer lands; a different answer moves it over the
     * bus, a transient list failure retries quietly behind it, and a later change supersedes this one.
     */
    fun resolveBehindPage(config: Config, shown: String) {
        Log.i(TAG, "home dashboard changed — resolving it behind the connected page")
        invalidate()
        resolution = remembered(config.homeDashboardOwner(), shown)
        resolveBehindLoad(config)
    }

    /** Ask again behind a page just sent to the home held now; the answer may still move it. */
    fun resolveBehindLoad(config: Config) {
        provisionalEpoch = navigationEpoch
        resolve(config)
    }

    private fun remembered(owner: HomeDashboardResolutionOwner, path: String) = OwnedHomeDashboardResolution(
        owner,
        EntityLearningProtocol.HomeDashboardResolution(path, EntityLearningProtocol.HomeDashboardSource.CACHED),
        confirmed = false,
    )

    fun resolve(config: Config) {
        val owner = config.homeDashboardOwner()
        val owned = resolution?.takeIf { it.owner == owner && config.canOpenCentralAutoHome(it.resolution.path) }
        if (owned == null && resolution?.owner == owner) resolution = null
        fun cachedPath() = config.cachedHomeDashboardLaunchPath()?.takeIf { config.canOpenCentralAutoHome(it) }
        if (owned != null && owned.confirmed) {
            val path = owned.resolution.path
            if (path == null) {
                host.block(R.string.no_dashboard_title, R.string.no_dashboard_detail, AdmissionOutcome.NO_LEGAL_DASHBOARD)
            } else {
                host.build(config, path)
            }
            return
        }
        // Launch accelerator, no-renderer branch. This is the ordinary cold-start route — a fresh
        // process (and a genuine activity recreation, which brings a new instance with no page)
        // arrives here, not at the still-held-renderer branch below. It also carries every rebuild
        // that tore the renderer down first, which is why it comes BEFORE the in-flight-job early
        // return: a renderer crash while the authenticated resolution is running would otherwise
        // leave the panel blank until that resolution finishes or fails, defeating the immediate
        // cached fallback at the one moment it is most needed.
        if (page.surface == null) {
            (owned?.resolution?.path ?: cachedPath())?.let { path ->
                if (owned == null) {
                    resolution = remembered(owner, path)
                }
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$path renderer=none " +
                        "(cold start or rebuild) — the authenticated resolution refreshes behind it",
                )
                host.build(config, path)
                provisionalEpoch = navigationEpoch
            }
        }
        if (checkingOwner == owner && job?.isActive == true) return
        job?.cancel()
        val ticket = attempts.start(owner)
        checkingOwner = owner
        // Launch accelerator, still-held-renderer branch: the last path a live resolution produced for
        // this exact owner (endpoint + credential + configured home_dashboard) navigates immediately,
        // and the authenticated resolution below re-runs behind the rendering page. Its answer always
        // wins — the same path confirms the page, a different one corrects it, a confirmed empty list
        // clears the cache.
        //
        // Reachable only when this activity instance still holds a renderer from an earlier load (an
        // in-process relaunch or admission retry, where no teardown intervened). The branch above has
        // already accelerated every launch that started with no renderer, and its provisional
        // resolution makes `provisionalPath` non-null, so the two sites are mutually exclusive.
        var provisionalPath = resolution?.takeIf { it.owner == owner && !it.confirmed }
            ?.resolution?.path
        if (provisionalPath == null && owned == null) {
            cachedPath()?.let { cached ->
                provisionalPath = cached
                resolution = remembered(owner, cached)
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$cached renderer=held " +
                        "(relaunch over the renderer this activity still holds) — " +
                        "the authenticated resolution refreshes behind it",
                )
                host.build(config, cached)
                provisionalEpoch = navigationEpoch
            }
        }
        if (provisionalPath == null) screens.showFindingDashboard()
        job = scope.launch {
            val answer = withContext(Dispatchers.IO) {
                ask(
                    owner.configuredPath,
                    {
                        page.held && attempts.owns(ticket, readConfig().homeDashboardOwner())
                    },
                    // Refreshing behind a rendered provisional page PROMISES a live answer, so the
                    // process-local authority must not answer for it: a warm relaunch would
                    // otherwise miss an account-default change, a removed dashboard or revoked
                    // access and confirm the cached path against a stale in-process result.
                    provisionalPath != null || (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY &&
                        io.panelassistant.android.util.DashboardPath.followsAccountDefault(owner.configuredPath)),
                )
            }
            answered(ticket, answer)
        }
    }

    private fun answered(ticket: HomeDashboardResolutionAttemptGate.Ticket, answer: EntityLearningProtocol.HomeDashboardResolution?) {
        val currentConfig = readConfig()
        val currentOwner = currentConfig.homeDashboardOwner()
        if (!page.held || !attempts.owns(ticket, currentOwner)) return
        checkingOwner = null
        val shownPath = resolution
            ?.takeIf { it.owner == currentOwner && !it.confirmed }
            ?.resolution?.path
        if (answer == null) {
            // A transient failure neither erases the persisted cache nor tears down the page it
            // admitted: with the provisional dashboard rendering, retry quietly behind it.
            if (shownPath == null || page.surface == null) {
                host.block(R.string.dashboard_list_unavailable, R.string.dashboard_list_unavailable_detail, AdmissionOutcome.DASHBOARD_LIST_UNREADABLE)
            } else {
                screens.retryQuietly(AdmissionOutcome.DASHBOARD_LIST_UNREADABLE, R.string.dashboard_list_unavailable)
            }
            return
        }
        retry.reset()
        if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) currentConfig.synchronizedTransaction {
            io.panelassistant.android.dashboard.AutoScopeVerification.rendererResolved(currentConfig, answer.path)
        }
        resolution = liveHomeDashboardResolution(currentOwner, answer)
        val launchOwner = HomeDashboardLaunchCache.ownerFingerprint(
            currentOwner.authOwner, currentOwner.configuredPath,
        )
        if (answer.path == null) {
            // Confirmed by a COMPLETED list read — distinct from the transient branch above: the
            // account has no legal dashboards, so replaying the cache next launch would navigate
            // somewhere the list just proved unreachable. The cache goes with the screen.
            if (!currentConfig.clearHomeDashboardLaunchPathIfOwned(launchOwner)) {
                // The durable delete did not commit, so the stale row is still there for the next
                // launch (or a Retry) to replay. Reporting the settled no-dashboard state here
                // would claim a convergence that did not happen; keep the retry armed instead so
                // the invalidation is attempted again.
                Log.e(TAG, "home dashboard cache invalidation did not commit — retrying before settling")
                host.block(R.string.no_dashboard_title, R.string.no_dashboard_cache_clear_detail, AdmissionOutcome.DASHBOARD_LIST_UNREADABLE)
                return
            }
            host.block(R.string.no_dashboard_title, R.string.no_dashboard_detail, AdmissionOutcome.NO_LEGAL_DASHBOARD)
            return
        }
        currentConfig.setHomeDashboardLaunchPathIfOwned(launchOwner, answer.path)
        host.homeKnown(currentConfig)
        Log.i(TAG, "home dashboard resolved source=${answer.source} path=${answer.path}")
        val askedAt = provisionalEpoch
        provisionalEpoch = null
        when {
            shownPath == null || page.surface == null -> host.build(currentConfig, answer.path)
            HomeDashboardLaunchCache.refreshOutcome(shownPath, answer) ==
                HomeDashboardLaunchCache.RefreshOutcome.CORRECTED -> {
                // A navigation chosen AFTER the provisional page (Home Assistant navigate, idle return,
                // pull-to-refresh target, a relaunch load) outranks the correction: the resolved
                // value is already stored for every later navigation, but the page the user is
                // looking at is not yanked back.
                if (navigationEpoch != askedAt) {
                    Log.i(
                        TAG,
                        "home dashboard corrected $shownPath -> ${answer.path} in store only — newer navigation wins on screen",
                    )
                } else {
                    Log.i(TAG, "home dashboard corrected $shownPath -> ${answer.path} (cached path superseded)")
                    moveTo(answer.path)
                }
            }
            else -> Unit // CONFIRMED — the rendering page is already the resolved dashboard
        }
    }

    /** Move an already rendering page onto the corrected home dashboard: instantly over the external
     *  bus when the frontend is live, otherwise a fresh load of the corrected target — a mid-load or
     *  interstitial page would otherwise finish on the superseded dashboard and stay there.
     *
     *  A bus navigate has no page-load events, so its completion is PROVEN, not assumed: one bounded
     *  verification reads the page's location afterwards and, if the correction did not land (and no
     *  newer navigation arrived meanwhile), escalates to the full corrected load, whose handshake
     *  watchdog then owns convergence. Without this a silently dropped bus command would leave the
     *  screen on the superseded dashboard while store and resolution both claim the corrected one. */
    private fun moveTo(path: String) {
        if (page.surface == null) return
        if (page.connected && !page.authLatched && !page.reconnecting) {
            navigate(path)
            val issuedEpoch = navigationEpoch
            val generation = page.generation
            main.postDelayed(
                {
                    if (!page.held) return@postDelayed
                    if (!page.current(generation, page.surface) || navigationEpoch != issuedEpoch) return@postDelayed
                    val currentPath = runCatching { android.net.Uri.parse(page.surface?.getUrl()).path }.getOrNull()
                    if (!HomeDashboardLaunchCache.correctionConverged(currentPath, path)) {
                        Log.w(TAG, "home dashboard correction unverified after bus navigate — loading the corrected target")
                        host.loadAfresh()
                    }
                },
                CORRECTION_VERIFY_MS,
            )
            return
        }
        host.loadAfresh()
    }

    fun navigate(path: String, replace: Boolean = true) {
        idleReturnLatch.otherNavigation()
        sendNavigate(path, replace)
    }

    private fun sendNavigate(path: String, replace: Boolean) {
        sentTo(path)
        bridge.navigate(path, replace)
    }

    /** The app sends the page to [path], over the bus or by a load. */
    fun sentTo(path: String) {
        pageChosen(path)
        aimedAt(path)
    }

    /** The frontend's answer to a navigation sent to it. */
    fun navigateAnswered(path: String, success: Boolean) = idleReturnLatch.completed(path, success)

    /** Like every chosen navigation ([navigate]), a notification card's link ends an idle return's hold. */
    fun linkFollowed() = idleReturnLatch.otherNavigation()

    /** The page is about to go back in its history. */
    fun wentBack() {
        pageChosen()
        idleReturnLatch.otherNavigation()
    }

    /** The page's address changed, with or without a load. */
    fun pageHistory(url: String) {
        idleReturnLatch.pageAt(url)
        pageWentTo(url)
    }

    /** The page is at, or on its way to, [url]: anywhere the app did not send it is someone's choice. */
    fun pageWentTo(url: String) {
        if (isForeign(url)) pageChosen()
    }

    /** Every navigation that CHOOSES a target — bus navigates (user, Home Assistant, idle return, correction),
     *  full loads of a chosen URL, and navigation observed inside the frontend itself — bumps this.
     *  Mechanical reloads of the same target do not, and neither does going to [target] while it is the
     *  provisional home the pending correction will replace (an idle return or reload right after a home
     *  dashboard change): that chooses nothing new. The async cache correction compares against it
     *  so it can never overwrite a navigation that arrived after the provisional page was chosen. */
    fun pageChosen(target: String? = null) {
        val provisional = resolution?.takeIf { !it.confirmed && provisionalEpoch != null }
            ?.resolution?.path
        if (target != null && provisional != null && normalizeDashboardTarget(target) == normalizeDashboardTarget(provisional)) return
        navigationEpoch++
    }

    /** Record what the app itself last aimed the page at, so frontend-observed navigation to the
     *  SAME dashboard (our own load echoing back, or a redirect within it) is not mistaken for the
     *  user going somewhere else. */
    fun aimedAt(path: String) {
        aimedRoute = path
    }

    /** True when a frontend-observed location names a different dashboard from the one the app last
     *  aimed at — i.e. genuine user/SPA navigation away from it. An unparseable or same-root
     *  location is deliberately NOT treated as foreign: over-counting would cancel legitimate
     *  corrections, and the correction is a convenience while being pulled off a page is not. */
    private fun isForeign(url: String): Boolean {
        val observed = runCatching { android.net.Uri.parse(url).path }.getOrNull() ?: return false
        val claimed = aimedRoute ?: return false
        // Once the frontend has connected, the page belongs to the user: ANY route change is their
        // choice, including a view change inside the same dashboard (/alpha -> /alpha/view-2),
        // which a root-only comparison silently allowed a delayed correction to overrule. Before the
        // first connection the page is still OUR load settling — the frontend normalising to a
        // default view, or a server redirect — so only a different dashboard root counts, otherwise
        // every launch would cancel its own correction.
        val foreign = if (page.connected) {
            HomeDashboardLaunchCache.sameDashboardRoute(observed, claimed).not()
        } else {
            io.panelassistant.android.util.DashboardPath.let { it.firstSegment(observed) != it.firstSegment(claimed) }
        }
        if (foreign) aimedRoute = observed
        return foreign
    }

    /** Any touch, and the screen waking, restarts the idle clock. */
    fun touched() { lastTouchAt = SystemClock.elapsedRealtime() }

    fun startIdleReturn() {
        touched()
        main.postDelayed(idleCheck, IDLE_CHECK_MS)
    }

    /** Idle return-to-home (opt-in): after the configured minutes with no touch, swap the frontend back
     *  to the home dashboard — a bus navigate with replace, so it's instant and keeps history flat. */
    private fun onIdleCheck() {
        if (!page.held) return
        main.postDelayed(idleCheck, IDLE_CHECK_MS)
        if (!screenAwake() || !page.connected || page.authLatched) return
        val config = readConfig()
        val minutes = config.dashboardIdleReturnMin
        val current = runCatching { android.net.Uri.parse(page.surface?.getUrl()) }.getOrNull()
        val tick = DashboardIdleReturnPolicy.tick(
            minutes = minutes,
            idleMs = SystemClock.elapsedRealtime() - lastTouchAt,
            homeDashboard = { path(config) },
        ) { home ->
            DashboardIdleReturnPolicy.target(
                currentPath = current?.path.orEmpty(),
                currentQuery = current?.encodedQuery,
                currentFragment = current?.fragment,
                homeDashboard = home,
            )
        }
        if (idleUnresolvedNotice.shouldLog(tick)) {
            Log.w(TAG, "idle ${minutes}min — home dashboard not resolved yet; idle return waits for it")
        }
        if (tick !is DashboardIdleReturnPolicy.Tick.Return || !idleReturnLatch.admit(tick, page.surface?.getUrl().orEmpty())) return
        Log.i(TAG, "idle ${minutes}min — returning to home dashboard (/${tick.target})")
        sendNavigate(tick.target, replace = true)
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
        const val CORRECTION_VERIFY_MS = 10_000L        // bus correction must prove itself by then
        const val IDLE_CHECK_MS = 60_000L               // idle return-to-home tick
    }
}
