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

    // Counts every navigation that CHOOSES a target — bus navigates (user, Home Assistant, correction), full
    // loads of a chosen URL, and navigation observed inside the frontend itself — but no reload of the same
    // target; and that count when the page was last sent to the provisional home. A correction applies only
    // while they still match, so it can never overwrite a navigation that arrived after that.
    private var navigationEpoch = 0L
    private var provisionalEpoch: Long? = null

    /** A route the page is at or was sent to. A dashboard's root also stands for the view its frontend opens there by
     *  itself, often seconds after connecting. It does that once: the next view is someone's choice. Where the
     *  page says it is, is read without an ending such as `?kiosk=1`, so routes that differ only there share it. */
    private class Place(val route: String, val firstView: FirstView = FirstView()) {
        /** Whether a page at [observed] is here. That can be how the first view shows itself, so it is remembered. */
        fun isAt(observed: String): Boolean {
            if (listOfNotNull(route, firstView.path).any { HomeDashboardLaunchCache.sameDashboardRoute(observed, it) }) return true
            if (firstView.path != null || !HomeDashboardLaunchCache.isViewOf(observed, route)) return false
            firstView.path = observed
            return true
        }
    }

    private class FirstView { var path: String? = null }

    // Where the page is, then each corrected home it was sent to since, in order: it can still say it is at any of
    // them. Anywhere else is someone moving it, which outranks a pending correction.
    private var places = emptyList<Place>()

    /** The page was sent to a corrected home and has not got there, nor has anyone taken it elsewhere. */
    private var onItsWay = false
    private var moves = 0

    /** The corrected home the page is on its way to, unless home is being asked for again. A reload repeats the page
     *  on screen, so one made meanwhile has to open this instead or it brings the old home back. */
    val movingTo: String? get() = lastPath?.takeIf { onItsWay && provisionalEpoch == null }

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
        expect(known.copy(confirmed = false))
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
        expect(remembered(config.homeDashboardOwner(), shown))
        resolve(config)
    }

    /** Hold [home] until Home Assistant confirms or replaces it. The page is sent there after this, never before:
     *  a page sent to [home] chose nothing new, and one sent elsewhere (a navigation that was waiting) did. */
    private fun expect(home: OwnedHomeDashboardResolution) {
        resolution = home
        provisionalEpoch = navigationEpoch
    }

    private fun remembered(owner: HomeDashboardResolutionOwner, path: String) = OwnedHomeDashboardResolution(
        owner,
        EntityLearningProtocol.HomeDashboardResolution(path, EntityLearningProtocol.HomeDashboardSource.CACHED),
        confirmed = false,
    )

    fun resolve(config: Config) {
        val owner = config.homeDashboardOwner()
        // Which dashboard the entity filter is for limits the page about to be made, not the one already up: a home
        // shown until the answer stays held, or a changed setting would take the connected page away to ask.
        val owned = resolution?.takeIf {
            it.owner == owner && (page.surface != null && !it.confirmed || config.canOpenCentralAutoHome(it.resolution.path))
        }
        if (owned == null && resolution?.owner == owner) {
            resolution = null
            job?.cancel() // asked behind a page now gone: ask again, and say so on screen
        }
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
                expect(owned ?: remembered(owner, path))
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$path renderer=none " +
                        "(cold start or rebuild) — the authenticated resolution refreshes behind it",
                )
                host.build(config, path)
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
                expect(remembered(owner, cached))
                Log.i(
                    TAG,
                    "home dashboard cache-accelerated launch path=$cached renderer=held " +
                        "(relaunch over the renderer this activity still holds) — " +
                        "the authenticated resolution refreshes behind it",
                )
                host.build(config, cached)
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
            // A page still on its way is not on the home it was sent to, so it is moved even when that is the answer.
            onItsWay || HomeDashboardLaunchCache.refreshOutcome(shownPath, answer) ==
                HomeDashboardLaunchCache.RefreshOutcome.CORRECTED -> {
                // A navigation chosen AFTER the provisional page (Home Assistant navigate, a link, the
                // person at the panel) outranks the correction: the resolved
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
     *  screen on the superseded dashboard while store and resolution both claim the corrected one.
     *
     *  A refused login keeps its page: whoever asks for another try then opens the corrected home. */
    private fun moveTo(path: String) {
        if (page.surface == null || page.authLatched) return
        if (!sameTarget(path, places.lastOrNull()?.route)) {
            val known = places.find { HomeDashboardLaunchCache.sameDashboardRoute(path, it.route) }
            places = places + Place(path, known?.firstView ?: FirstView())
        }
        onItsWay = true
        val move = ++moves
        if (page.connected) {
            navigate(path)
            val generation = page.generation
            main.postDelayed(
                {
                    if (!page.held || page.authLatched) return@postDelayed
                    if (!page.current(generation, page.surface) || move != moves || !onItsWay) return@postDelayed
                    if (HomeDashboardLaunchCache.correctionConverged(pathOf(page.surface?.getUrl()), path)) {
                        if (page.connected) endMove() // a page still loading only says where it is going
                    } else if (movingTo != null) {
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
        linkFollowed(path)
        bridge.navigate(path, replace)
    }

    /** The app sends the page to [path], over the bus or by a load. Its echo, and the first view its frontend then
     *  opens, are not someone going somewhere else.
     *
     *  Going to the provisional home (an idle return, the dashboard button, a load) chooses nothing the pending
     *  correction should respect: it puts the page back where that correction moves it from, wherever it was. */
    fun sentTo(path: String) {
        val provisional = resolution?.takeIf { !it.confirmed && provisionalEpoch != null }?.resolution?.path
        if (sameTarget(path, provisional)) {
            provisionalEpoch = navigationEpoch
        } else {
            navigationEpoch++
        }
        if (!sameTarget(path, places.lastOrNull()?.route)) places = listOf(Place(path))
        onItsWay = onItsWay && sameTarget(path, lastPath)
    }

    private fun sameTarget(path: String, other: String?) =
        other != null && normalizeDashboardTarget(path) == normalizeDashboardTarget(other)

    /** The frontend's answer to a navigation sent to it. */
    fun navigateAnswered(path: String, success: Boolean) = idleReturnLatch.completed(path, success)

    /** The page is being sent to [path] by choice, here or by the bridge itself for a notification card's link:
     *  that also ends an idle return's hold. */
    fun linkFollowed(path: String) {
        idleReturnLatch.otherNavigation()
        sentTo(path)
    }

    /** The page is about to go back in its history. */
    fun wentBack() {
        navigationEpoch++
        endMove()
        idleReturnLatch.otherNavigation()
    }

    /** The page's address changed, with or without a load. */
    fun pageHistory(url: String) {
        idleReturnLatch.pageAt(url)
        pageWentTo(url)
        val at = pathOf(url)?.let(::placeOf) ?: return
        if (at < 0) return
        // The bus takes the page through its places in order. A load cancels what the bus had yet to do, so there
        // the page is at this place and nowhere after it.
        places = if (page.connected) places.drop(at) else listOf(places[at])
        if (places.size == 1 && sameTarget(places[0].route, lastPath)) onItsWay = false
    }

    /** The page is at, or on its way to, [url]: anywhere the app did not send it is someone's choice. An address that
     *  cannot be read is not: over-counting would cancel legitimate corrections. */
    fun pageWentTo(url: String) {
        val observed = pathOf(url) ?: return
        if (places.isEmpty() || placeOf(observed) >= 0) return
        // Once the frontend has connected, the page belongs to the user: ANY route change is their choice,
        // including a view change inside the same dashboard (/alpha/view-1 -> /alpha/view-2), which a root-only
        // comparison silently allowed a delayed correction to overrule. Before that the page is still OUR load
        // settling, on a view or by a server redirect, so only a different dashboard root counts. Counting either
        // would have every launch cancel its own correction.
        val sameRoot = io.panelassistant.android.util.DashboardPath.let { it.firstSegment(observed) == it.firstSegment(places.last().route) }
        if (!page.connected && sameRoot) return
        navigationEpoch++
        places = listOf(Place(observed))
        onItsWay = false
    }

    /** The page is taken to be where it was last sent. */
    private fun endMove() {
        places = places.takeLast(1)
        onItsWay = false
    }

    private fun placeOf(observed: String) = places.indexOfFirst { it.isAt(observed) }

    private fun pathOf(url: String?): String? = runCatching { android.net.Uri.parse(url).path }.getOrNull()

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
        sentTo(tick.target)
        bridge.navigate(tick.target, replace = true)
    }

    private companion object {
        const val TAG = DashboardActivity.TAG
        const val CORRECTION_VERIFY_MS = 10_000L        // bus correction must prove itself by then
        const val IDLE_CHECK_MS = 60_000L               // idle return-to-home tick
    }
}
