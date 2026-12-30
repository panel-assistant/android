package io.panelassistant.android

import android.content.Context
import android.database.SQLException
import android.net.ConnectivityManager
import android.util.Log
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.AutoScopeVerification
import io.panelassistant.android.dashboard.EntityLearningProtocol
import io.panelassistant.android.dashboard.readHomeDashboardResolution
import io.panelassistant.android.dashboard.withHaSocket
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.panelassistant.KtorPanelAssistantTransportConnector
import io.panelassistant.android.panelassistant.PanelAssistantCommandSink
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterRecovery
import io.panelassistant.android.panelassistant.PanelAssistantEntityFilterRuntime
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverRuntime
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantLogs
import io.panelassistant.android.panelassistant.PanelAssistantStateReporter
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.panelassistant.PanelAssistantTransportOwner
import io.panelassistant.android.panelassistant.PanelNotificationAudioSink
import io.panelassistant.android.panelassistant.PanelAssistantVoice
import io.panelassistant.android.panelassistant.PanelAssistantVoiceStream
import io.panelassistant.android.panelassistant.PanelLocalAccountCutover
import io.panelassistant.android.panelassistant.PanelLocalAccountManagement
import io.panelassistant.android.panelassistant.panelAssistantTransportDemand
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.sensors.DashboardHaApiSessionProvider
import io.panelassistant.android.sensors.HaExactEntityStreamOwner
import io.panelassistant.android.sensors.HaLifecycleCoordinator
import io.panelassistant.android.sensors.HaLifecycleRuntime
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.sensors.HaNetworkPath
import io.panelassistant.android.sensors.HaNetworkPathMonitor
import io.panelassistant.android.sensors.HaNetworkPathRuntime
import io.panelassistant.android.sensors.IcmpEchoSource
import io.panelassistant.android.sensors.KtorHaAmbientTransport
import io.panelassistant.android.sensors.KtorHaExactEntityStreamTransport
import io.panelassistant.android.sensors.PathProbeMonitor
import io.panelassistant.android.sensors.PathProbeRuntime
import io.panelassistant.android.util.AddressFamilyPolicy
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.DashboardPath
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal data class ResolvedFilterHome(val configured: String, val path: String, val rendererFence: Any?)

/** The transport has a granted hello but has not installed its management binding yet.
 * A live read here can resolve Auto even when the Activity is still behind the first-set hold. */
internal suspend fun resolveAcceptedFilterHome(
    config: Config,
    route: HaConnectionRoute?,
    accepted: io.panelassistant.android.panelassistant.PanelAssistantSession,
    whileCurrent: (() -> Unit) -> Unit,
    verifyLegacyRows: ((String, String, String, String, String) -> Boolean)? = null,
    resolve: suspend (String, () -> Boolean) -> EntityLearningProtocol.HomeDashboardResolution?,
): ResolvedFilterHome? {
    val home = config.homeDashboard
    val rendererFence = AutoScopeVerification.rendererFence()
    if (!DashboardPath.followsAccountDefault(home) || route == null || accepted.connection == null ||
        accepted.entryId == null || "entity_filter" !in accepted.capabilities) return null
    fun current(): Boolean {
        var owned = false
        whileCurrent {
            owned = config.synchronizedTransaction {
                config.homeDashboard == home && AutoScopeVerification.rendererFence() === rendererFence &&
                    HaConnectionRoutes.isCurrent(config, route) &&
                    HaConnectionRoutes.panelAssistantEntryId(config).let { it == null || it == accepted.entryId }
            }
        }
        return owned
    }
    if (!current()) return null
    val legacy = verifyLegacyRows?.let { config.synchronizedTransaction { captureLegacyAutoIdentity(config, route) } }
    val result = resolve(home, ::current) ?: return null
    if (result.source !in setOf(EntityLearningProtocol.HomeDashboardSource.USER_DEFAULT,
            EntityLearningProtocol.HomeDashboardSource.SYSTEM_DEFAULT, EntityLearningProtocol.HomeDashboardSource.FIRST_LEGAL) ||
        !current()) return null
    val path = result.path?.let(DashboardPath::root) ?: return null
    if (legacy != null && verifyLegacyRows != null && legacy.saved.dashboardPath == path) {
        // Keep the earlier independent account record and the live default as the proof for the
        // URL-owned selection. The legacy binder only adopts a UUID here; it cannot arm a local hold.
        bindLegacyAutoIdentity(config, route, accepted, { write ->
            whileCurrent {
                config.synchronizedTransaction {
                    if (AutoScopeVerification.rendererFence() === rendererFence &&
                        config.dashboardEntityInstanceKey == legacy.legacy && config.dashboardEntityDashboardPath == path) write()
                }
            }
        }, { _, _ -> result }, { old, stable, dashboard, record, ids ->
            captureLegacyAutoIdentity(config, route) == legacy && verifyLegacyRows(old, stable, dashboard, record, ids)
        })
    }
    return ResolvedFilterHome(home, path, rendererFence).takeIf { current() }
}

/**
 * An accepted hello binds this panel only while its route is still the current account's: it teaches the routes and
 * the entry, and its capabilities update the optional REST access grant and fallback key. Its Home Assistant facts replace
 * the stored set, and their listeners (Area, site, device link) follow.
 */
internal fun bindAcceptedHello(
    config: Config,
    route: HaConnectionRoute?,
    accepted: io.panelassistant.android.panelassistant.PanelAssistantSession,
    onBound: () -> Unit = {},
    whileCurrent: (() -> Unit) -> Unit = { it() },
    whileFilterSessionCurrent: ((() -> Unit) -> Unit)? = whileCurrent.takeIf { BuildConfig.ENTITY_FILTER_CENTRAL_ONLY },
    resolvedFilterHome: ResolvedFilterHome? = null,
    /** Captures setter authority in the same transaction that learns the accepted binding. */
    onBinding: (HaConnectionRoute) -> Unit = {},
    /** Runs here, on the owner's IO worker, never in the HTTP request path. */
    resolve: (String) -> List<java.net.InetAddress> = { host -> java.net.InetAddress.getAllByName(host).toList() },
): Boolean {
    if (route == null || !HaConnectionRoutes.isCurrent(config, route)) return false
    // The route carries the epoch from before this lookup. Learning the first binding can advance it,
    // so validate that original route and hold the configuration lock through learning and the grants.
    val peers = sessionPeers(accepted.connectedPeer, route.url, resolve)
    var filterRoute: HaConnectionRoute? = null
    val home = config.homeDashboard
    fun recordBinding() = config.synchronizedTransaction {
        if (!HaConnectionRoutes.isCurrent(config, route)) return@synchronizedTransaction false
        val connection = accepted.connection
        val updateRest = config.restApiSessionUpdate(
            accepted.capabilities, peers, accepted.restApiFallbackKey, accepted.integrationVersion,
        )
        val previousEntry = if (whileFilterSessionCurrent != null) HaConnectionRoutes.panelAssistantEntryId(config) else null
        val recorded = if (connection != null) {
            HaConnectionRoutes.learn(config, route, connection, accepted.entryId, update = updateRest)
        } else {
            updateRest == null || config.durableCommit(updateRest)
        }
        if (recorded && whileFilterSessionCurrent != null && connection != null && accepted.entryId != null &&
            (previousEntry == null || previousEntry == accepted.entryId) && "entity_filter" in accepted.capabilities) {
            filterRoute = HaConnectionRoutes.current(config)
        }
        if (recorded) onBinding(HaConnectionRoutes.current(config))
        recorded
    }
    // Peer lookup can outlive this session even when its successor uses the same route.
    var bound = false
    whileCurrent { bound = recordBinding() }
    if (!bound) return false
    filterRoute?.let { learned ->
        whileFilterSessionCurrent?.invoke {
            config.synchronizedTransaction {
                if (HaConnectionRoutes.isCurrent(config, learned) && config.homeDashboard == home &&
                    HaConnectionRoutes.panelAssistantEntryId(config) == accepted.entryId) {
                    val automatic = DashboardPath.followsAccountDefault(home)
                    val path = if (automatic) resolvedFilterHome?.takeIf {
                        it.configured == home && it.rendererFence === AutoScopeVerification.rendererFence()
                    }?.path else DashboardPath.root(home)
                    val uuid = checkNotNull(accepted.connection).instanceId
                    if (automatic) AutoScopeVerification.forgetCentral()
                    if (path != null && bindFreshFilterIdentity(config, path, uuid) && automatic) {
                        AutoScopeVerification.confirmCentral(learned, checkNotNull(accepted.entryId), uuid, home, path)
                    }
                }
            }
        }
    }
    // Before the session captures which instance its filter requests may name.
    accepted.connection?.let { io.panelassistant.android.dashboard.EntityLearningRuntime.adoptAcceptedInstance(it.instanceId, whileCurrent) }
    io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.replace(config, route, accepted.haFacts, accepted.token)
    io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.hello(
        config, accepted.token, accepted.presenceOffer, accepted.presence, accepted.presenceReplied,
    )
    io.panelassistant.android.panelassistant.PanelAssistantLightsStore.hello(
        config, accepted.token, accepted.lightsOffer, accepted.lights, accepted.lightsReplied,
    )
    onBound()
    return true
}

/** Called under the current accepted session and config locks, after Core proved its own UUID. */
private fun bindFreshFilterIdentity(config: Config, path: String, uuid: String): Boolean {
    val origin = canonicalHaOrigin(config.haUrl) ?: return false
    val stableKey = EntityLearningProtocol.hash("ha-instance:$uuid")
    val alreadyVerified = config.dashboardEntityInstanceUuid == uuid && config.dashboardEntityInstanceKey == stableKey &&
        config.dashboardEntityInstanceOrigin == origin
    if (!alreadyVerified && !config.canBindFreshCentralFilterTarget(stableKey, origin, path)) return false
    if (alreadyVerified && config.dashboardEntityDashboardPath == path) return true
    if (config.prepareDashboardEntityInstance(origin, path, stableKey) != stableKey) return false
    return alreadyVerified || config.adoptDashboardEntityInstance(origin, path, uuid, stableKey, stableKey)
}

/**
 * A push of what Panel Assistant states on session [session]: a presence result (`presence.update`) goes to the
 * presence store, a lights result (`lights.update`) to the lights store, Home Assistant facts to the facts store.
 * Returns what was stored, empty when refused.
 */
internal fun storeStatedPush(config: Config, op: String, args: org.json.JSONObject, session: String, admit: () -> Boolean): Set<String> =
    when (op) {
        io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol.MANAGE_PRESENCE_UPDATE ->
            if (io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.push(config, args, session, admit)) setOf(op) else emptySet()
        io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol.MANAGE_LIGHTS_UPDATE ->
            if (io.panelassistant.android.panelassistant.PanelAssistantLightsStore.push(config, args, session, admit)) setOf(op) else emptySet()
        else -> io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.mergePush(config, op, args, session, admit)
    }

internal fun Config.panelAssistantTransportDemand(identity: PanelAssistantHelloIdentity): PanelAssistantTransportDemand? {
    val auth = haAuthSnapshot()
    return panelAssistantTransportDemand(auth.stableOwner(), auth.accessToken.isNotBlank(), identity)?.copy(
        routeEpoch = haRouteEpoch(),
        builtinDashboard = RendererResolver.resolveControlPackage(dashboardPackage) == RendererResolver.BUILTIN,
        filterDashboard = if (!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) null else if (DashboardPath.followsAccountDefault(homeDashboard)) {
            // A changed launch hint requests a new hello. Admission always repeats the authenticated read.
            "auto:" + cachedHomeDashboardLaunchPath()?.let(DashboardPath::root).orEmpty()
        } else dashboardEntityScopePath(homeDashboard),
    )
}

/**
 * The service's transport refresh: one coherent read of the demand (credential and route epoch under the lock every
 * configuration commit takes), published only if no later read has been published.
 */
internal fun Config.transportDemandRefresh(
    identity: () -> PanelAssistantHelloIdentity,
    publishIfRunning: (() -> Unit) -> Boolean,
) = LatestReadPublication(
    read = { panelAssistantTransportDemand(identity()) },
    coherently = { capture -> synchronizedTransaction(capture) },
    publishIfRunning = publishIfRunning,
)

/**
 * Publish a value read outside [publishIfRunning]'s lock so that a read older than one already published never
 * replaces it. Two refreshes (an account cutover's callback and a network reconfiguration) can each read before the
 * other publishes; without this an older read could publish last and leave the transport on a retired credential.
 * The order number and the read are taken together in [coherently], under the lock every commit takes, so read
 * order is commit order; every committed change is followed by its own refresh.
 */
internal class LatestReadPublication<D>(
    private val read: () -> D,
    private val coherently: (() -> Pair<Long, D>) -> Pair<Long, D>,
    /** Runs the block under the owner's lock when the owner is running; returns whether it ran. */
    private val publishIfRunning: (() -> Unit) -> Boolean,
) {
    private val reads = java.util.concurrent.atomic.AtomicLong()
    /** Guarded by [publishIfRunning]'s lock. */
    private var published = 0L

    fun refresh(publish: (D) -> Unit): Boolean {
        val (order, value) = coherently { reads.incrementAndGet() to read() }
        return publishIfRunning {
            if (order > published) {
                published = order
                publish(value)
            }
        }
    }
}

/** Retire the binding at its configuration write, even before the service publishes new demand. */
internal fun Config.withBackupReclaimOwner(
    teardown: ServiceTeardownBoundary,
    demand: PanelAssistantTransportDemand,
    action: () -> String?,
): String? = synchronizedTransaction {
    if (haRouteEpoch() != demand.routeEpoch || haAuthSnapshot().stableOwner() != demand.credential) {
        "session_closed"
    } else {
        teardown.whileRunning("session_closed", action)
    }
}

/**
 * An authenticated removal retires a current legacy session grant. After explicit recovery sign-in,
 * the matching proof admits the new Core's setup read and preserves the REST policy.
 */
internal fun releaseRemovedEntry(
    config: Config,
    route: HaConnectionRoute?,
    readdSetupProof: String? = null,
): Boolean {
    if (route == null) return false
    return config.synchronizedTransaction {
        when {
            !sameBinding(config, route) -> false
            readdSetupProof != null -> config.allowRemovedPanelSetup(readdSetupProof)
            config.managedReaddSetupProof() != null || HaConnectionRoutes.isManaged(config, route.owner) -> false
            else -> config.forgetRestApiSession()
        }
    }
}

/**
 * Whether [route]'s binding is still the panel's: the same account and route epoch. The selected URL may move with
 * reachability, so whole-route equality is too strict; a binding change moves the owner or the epoch
 * ([forgetHaRoutes]). Callers hold the config lock, the fence binding changes take.
 */
private fun sameBinding(config: Config, route: HaConnectionRoute): Boolean =
    HaConnectionRoutes.current(config).let { it.owner == route.owner && it.epoch == route.epoch }

/** A durable account or route change retires clock authority before renderer/reconfigure callbacks run. */
internal fun Config.isHaTimeBindingCurrent(binding: HaConnectionRoute?): Boolean =
    binding != null && HaConnectionRoutes.current(this) == binding

/**
 * The addresses Home Assistant may call the panel from: the session's connected peer, then every address the route
 * URL's host resolves to (a literal is itself). A failed lookup keeps the connected peer alone; with no connected
 * peer the result is empty, which keeps the last recorded set.
 */
internal fun sessionPeers(
    connected: java.net.InetAddress?,
    routeUrl: String,
    resolve: (String) -> List<java.net.InetAddress>,
): List<java.net.InetAddress> {
    connected ?: return emptyList()
    val host = runCatching { java.net.URI(routeUrl).host }.getOrNull()?.removePrefix("[")?.removeSuffix("]")
    val resolved = host?.takeIf(String::isNotEmpty)?.let { runCatching { resolve(it) }.getOrNull() }.orEmpty()
    return (listOf(connected) + resolved).distinct()
}

/**
 * The service's long-lived links to Home Assistant and their health: the exact-entity stream, the
 * native Panel Assistant transport and its demand, the layer-3 path probe, the network-path monitor
 * and the Home Assistant lifecycle coordinator. Built once, after configuration and before the HTTP
 * server; [installRuntimeHolders] publishes them when the runtime starts and [close] retires them.
 *
 * [runtime] and [server] are read when used, never captured: both are built after this owner.
 */
internal class ServiceHaLinks(
    private val context: Context,
    private val scope: CoroutineScope,
    private val config: Config,
    private val teardownBoundary: ServiceTeardownBoundary,
    panelAssistantReporter: PanelAssistantStateReporter,
    panelAssistantCommands: PanelAssistantCommandSink,
    panelAssistantVoice: PanelAssistantVoice,
    voiceStream: PanelAssistantVoiceStream,
    submitNotificationAudio: (Any, String?, Boolean, () -> Boolean, () -> Boolean) -> Long?,
    cancelNotificationAudio: (Any) -> Unit,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val server: () -> PaneldServer,
    retryPendingAdbReplacement: () -> Unit,
    panelAssistantLogs: PanelAssistantLogs? = null,
    panelAssistantBluetooth: io.panelassistant.android.panelassistant.PanelAssistantBluetooth? = null,
    bluetoothConnections: io.panelassistant.android.bluetooth.PanelGattHub? = null,
    wakeClips: io.panelassistant.android.assist.WakeClips? = null,
    /** Disabled by default. An injected factory creates one fresh owner using the socket clock. */
    filterLoadFactory: ((() -> Long) -> PanelAssistantFilterLoadOwner)? = null,
    /** Explicit source-only assembly. Normal service construction supplies no runtime. */
    filterRuntimeFactory: ((() -> Long, io.panelassistant.android.panelassistant.PanelAssistantBlobs) -> PanelAssistantEntityFilterRuntime)? = null,
) {
    val haSocketClock: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    /** Declared before init: a refresh can be requested by anything init wires. */
    private val demandRefresh = config.transportDemandRefresh(::panelAssistantHelloIdentity) { publish ->
        runtime().runIfRunning { publish() }
    }
    val haSessionAuthority: DashboardHaApiSessionProvider
    val haApi: KtorHaAmbientTransport
    private val filterObserverPublication: PanelAssistantFilterObserverRuntime.Publication?
    lateinit var haPathProbe: PathProbeMonitor
        private set
    lateinit var haExactEntityStream: HaExactEntityStreamOwner
        private set
    lateinit var panelAssistantTransport: PanelAssistantTransportOwner
        private set
    lateinit var haLifecycle: HaLifecycleCoordinator
        private set
    lateinit var haNetworkPath: HaNetworkPathMonitor
        private set

    /** The presence offer and its restatement, and every Home Assistant read made over the Panel Assistant session. */
    val panelAssistantRequests = io.panelassistant.android.panelassistant.PanelAssistantSessionRequests(
        offer = { io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.offer(config) },
        lightsOffer = { io.panelassistant.android.panelassistant.PanelAssistantLightsStore.offer(config) },
        onLightsRestated = { token, offered, code ->
            io.panelassistant.android.panelassistant.PanelAssistantLightsStore.restated(config, token, offered, code)
        },
        onRestated = { token, offered, code ->
            io.panelassistant.android.panelassistant.PanelAssistantPresenceStore.restated(config, token, offered, code)
        },
    )

    init {
        require(filterRuntimeFactory == null || filterLoadFactory == null)
        haSessionAuthority = DashboardHaApiSessionProvider(config)
        haApi = KtorHaAmbientTransport()
        // The layer-3 probe is constructed before the transport so the transport can report the
        // address each route connects on straight to it. It measures the path the dashboard is
        // actually using; a fresh resolution could name a family the connect race already rejected.
        haPathProbe = PathProbeMonitor(
            source = IcmpEchoSource(),
            // The layer-3 verdict goes straight to the one owner of the prominent warning, so a
            // measured path fault raises the banner and the panel chip rather than sitting in a
            // diagnostics line nobody reads until they are already debugging.
            // Guarded: the probe is constructed first, and a diagnostic must never be the thing
            // that crashes the service it is diagnosing.
            onVerdict = { verdict ->
                if (::haNetworkPath.isInitialized) haNetworkPath.onPathProbeVerdict(verdict)
            },
        )
        haExactEntityStream = HaExactEntityStreamOwner(
            scope = scope,
            auth = haSessionAuthority,
            transport = KtorHaExactEntityStreamTransport(
                haApi,
                socketFamilyPolicy = { AddressFamilyPolicy.fromConfig(config.addressFamily) },
                monotonicMillis = haSocketClock,
                onRouteConnected = { address, otherResolved -> haPathProbe.onRouteConnected(address, otherResolved) },
            ),
            monotonicMillis = haSocketClock,
        )
        // The native transport's own long-lived socket, on the same credential authority as the stream
        // above and the same address-family policy as every other Home Assistant socket.
        val managementBlobs = io.panelassistant.android.panelassistant.PanelAssistantBlobs(haSessionAuthority)
        val filterRuntime = filterRuntimeFactory?.invoke(haSocketClock, managementBlobs)
        val filterLoads = filterRuntime?.loads ?: filterLoadFactory?.invoke(haSocketClock)
        // Guarded by Config's transaction lock; the accepted hello may itself advance the route epoch.
        var timeBinding: HaConnectionRoute? = null
        panelAssistantTransport = PanelAssistantTransportOwner(
            scope = scope,
            auth = haSessionAuthority,
            connector = KtorPanelAssistantTransportConnector(
                socketFamilyPolicy = { AddressFamilyPolicy.fromConfig(config.addressFamily) },
            ),
            monotonicMillis = haSocketClock,
            filterReporter = filterLoads?.reporter,
            filterLoads = filterLoads,
            filterRecovery = filterRuntime?.recovery,
            onFilterApplied = ::refreshFilterApplied,
            onFilterGrantChanged = BuiltinDashboard::onEntityFilterGrantChanged,
            addresses = {
                val primary = runCatching {
                    val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    cm?.getLinkProperties(cm.activeNetwork)?.linkAddresses.orEmpty().map { it.address }
                }.getOrDefault(emptyList())
                io.panelassistant.android.util.localPanelAddresses(primary)
            },
            screenAccess = { builtin -> server().screenAccess(builtin) },
            restartTimes = { RestartHistory(context).usual() },
            reporter = panelAssistantReporter,
            observeForHello = {
                val observed = runtime().observe() ?: return@PanelAssistantTransportOwner false
                observed.value.core.observeForNativeHello { runtime().isCurrent(observed) }
            },
            commands = panelAssistantCommands,
            management = io.panelassistant.android.panelassistant.PanelAssistantManagement.of(
                { server().managementSnapshot() },
                { settings, admit -> server().applyManagedSettings(settings, admit) },
                door = { server().manageDoor() },
                managedProfiles = { op, args, admit -> server().managedProfileRequest(op, args, admit) },
                haFacts = { op, args, session, admit -> storeStatedPush(config, op, args, session, admit) },
                localAdb = io.panelassistant.android.panelassistant.LocalAdbRuntime.create(context, scope, config),
                blobs = managementBlobs,
                entityFilters = filterRuntime?.management,
                reclaim = { op, args, authenticated, admit ->
                    server().reclaimRequest(op, args, authenticated, managementBlobs, admit)
                },
                onRendererFleet = { scope.launch { server().reconcileRendererFleet() } },
                bluetoothConnections = bluetoothConnections,
                localAccount = PanelLocalAccountManagement(config, PanelLocalAccountCutover(config, onCommitted = {
                    scope.launch {
                        if (!teardownBoundary.isStopping) server().onPanelLocalAccountCommitted()
                    }
                    refreshPanelAssistantTransport()
                })),
            ) { op, args -> server().managementRequest(op, args, haSessionAuthority) },
            withReclaimBinding = { demand, action -> config.withBackupReclaimOwner(teardownBoundary, demand, action) },
            onConnected = config::markPanelAssistantConnected,
            onLifecycleNotice = { notice -> haLifecycle.onNativeNotice(notice) },
            onLifecycleSocketAuthenticated = { haLifecycle.onNativeSocketAuthenticated() },
            onLifecycleAuthenticated = { haLifecycle.onNativeAuthenticated() },
            onLifecycleDisconnected = { haLifecycle.onNativeDisconnected() },
            onLifecycleRetired = {
                haLifecycle.onNativeRetired()
                if (HaLifecycleRuntime.setNativeWatching(haLifecycle, false)) BuiltinDashboard.onHaLifecycleChanged()
            },
            voice = panelAssistantVoice,
            voiceStream = voiceStream,
            logs = panelAssistantLogs,
            wakeClips = wakeClips,
            blobs = managementBlobs,
            bluetooth = panelAssistantBluetooth,
            requests = panelAssistantRequests,
            timeSync = io.panelassistant.android.panelassistant.PanelAssistantTimeSync(
                reads = panelAssistantRequests,
                platform = io.panelassistant.android.platform.AndroidHaTime(context),
                enabled = { config.haTimeSyncEnabled && !teardownBoundary.isStopping },
            ),
            timeSyncCurrent = {
                config.isHaTimeBindingCurrent(timeBinding) && !teardownBoundary.isStopping
            },
            notifications = PanelNotificationRuntime,
            notificationAudio = PanelNotificationAudioSink { owner, url, critical, fresh, eligible ->
                if (config.notificationsEnabled) {
                    submitNotificationAudio(owner, url, critical, fresh) { config.notificationsEnabled && eligible() }
                } else null
            },
            notificationConfig = config,
            retireNotificationAudio = cancelNotificationAudio,
            sharedSettings = io.panelassistant.android.panelassistant.PanelAssistantSharedSettingsStore.of(config),
            onTransportFailure = { route -> HaConnectionRoutes.failed(config, route) },
            isManagedRoute = { route -> HaConnectionRoutes.isManaged(config, route.owner) },
            prepareFilterDocument = { session, accepted, whileCurrent ->
                session.route?.takeIf { route ->
                    !BuildConfig.ENTITY_FILTER_CENTRAL_ONLY && config.synchronizedTransaction { captureLegacyAutoIdentity(config, route, allowAdopted = true) != null }
                }?.let { route ->
                    io.panelassistant.android.dashboard.EntityLearningRuntime.bindLegacyAutoIdentity(route, accepted, whileCurrent)
                }
            },
            onFilterUnsupported = { session, accepted, whileCurrent ->
                if (!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) session.route?.let { route ->
                    var resumeLocal = false
                    whileCurrent { resumeLocal = config.releaseUnsupportedLegacyAutoHold(route, accepted) }
                    if (resumeLocal) io.panelassistant.android.dashboard.EntityLearningRuntime.retryBootstrap()
                }
            },
            onConnection = { session, accepted, whileCurrent ->
                val resolved = if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                    kotlinx.coroutines.withTimeoutOrNull(10_000L) {
                        resolveAcceptedFilterHome(
                            config, session.route, accepted, whileCurrent,
                            verifyLegacyRows = { legacy, stable, path, record, ids ->
                                try {
                                    AppState.existingLegacyAutoIdentity(context, legacy, stable, path, record, ids)
                                } catch (_: SQLException) {
                                    false
                                }
                            },
                        ) { home, current ->
                            val route = session.route ?: return@resolveAcceptedFilterHome null
                            val token = session.accessToken ?: return@resolveAcceptedFilterHome null
                            try {
                                var answer: EntityLearningProtocol.HomeDashboardResolution? = null
                                withHaSocket(config, route.url, token, route) { request ->
                                    answer = readHomeDashboardResolution({ command ->
                                        check(current())
                                        request(command)
                                    }, home, checkNotNull(accepted.connection).userId)
                                }
                                answer
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                } else null
                bindAcceptedHello(
                    config, session.route, accepted,
                    resolvedFilterHome = resolved,
                    onBinding = { timeBinding = it },
                    whileCurrent = whileCurrent,
                    onBound = {
                        scope.launch {
                            if (teardownBoundary.isStopping) return@launch
                            runCatching(retryPendingAdbReplacement).onFailure { error ->
                                Log.w(TAG, "ADB replacement settlement retry failed", error)
                            }
                        }
                    },
                )
            },
            readdSetupProof = { route ->
                config.synchronizedTransaction { config.managedReaddSetupProof().takeIf { sameBinding(config, route) } }
            },
            onEntryRemoved = { session, proof -> releaseRemovedEntry(config, session.route, proof) },
            checkPreferred = {
                val route = HaConnectionRoutes.preferredCandidate(config)
                if (route == null) false else {
                    val session = DashboardHaApiSessionProvider(config).resolve(false)
                    val token = session.accessToken
                    val authenticated = if (token != null && session.route == route) {
                        try {
                            val probe = KtorPanelAssistantTransportConnector { AddressFamilyPolicy.fromConfig(config.addressFamily) }.connect(route.owner.url, token)
                            probe.close()
                            true
                        } catch (_: Exception) { false }
                    } else false
                    HaConnectionRoutes.preferredResult(config, route, authenticated)
                }
            },
        )
        filterObserverPublication = filterLoads?.let { loads ->
            PanelAssistantFilterObserverRuntime.Publication.forManagedLoads(
                panelAssistantTransport, loads,
                appliedAuthority = filterRuntime?.let { runtime -> runtime::appliedAuthority },
            ) {
                !teardownBoundary.isStopping && runtime().isRunning()
            }
        }
        AppInstaller.livePanelUpdatePolicy = {
            if (teardownBoundary.isStopping) null else panelAssistantTransport.status.liveUpdatePolicy()
        }
        haLifecycle = HaLifecycleCoordinator(
            // elapsedRealtime, not wall clock: a Home Assistant restart is exactly when NTP is likely to
            // step the panel's clock, and the back-online window must not be shortened or extended by it.
            nowMs = { android.os.SystemClock.elapsedRealtime() },
            onChanged = {
                // Read the canonical snapshot rather than trusting a payload, so a diagnostic line
                // cannot report something the machine no longer holds.
                Log.i(TAG, "Home Assistant lifecycle: ${HaLifecycleRuntime.snapshot()?.state?.wireValue}")
                BuiltinDashboard.onHaLifecycleChanged()
            },
        )
        // The network-path monitor rides the same socket, the same clock and the same renderer poke.
        // Installed BEFORE it is bound, because binding announces the current demand at once and that
        // first verdict must already be readable by whoever the poke wakes.
        haNetworkPath = HaNetworkPathMonitor(
            nowMs = haSocketClock,
            // Second attribution signal: while Home Assistant has announced a shutdown or a start
            // over the Panel Assistant session, an unanswered probe is
            // the server's doing and must not be counted as loss. Read outside the monitor's lock.
            haRestarting = {
                when (HaLifecycleRuntime.snapshot()?.state) {
                    HaLifecycleState.SHUTTING_DOWN, HaLifecycleState.STARTING -> true
                    else -> false
                }
            },
            onChanged = { BuiltinDashboard.onHaLifecycleChanged() },
            // Startup is a known high-latency period whose figures describe this panel's own load
            // rather than the path, so observations inside it are discarded rather than judged. The
            // process start is read on the same monotonic clock every probe is stamped with.
            path = HaNetworkPath(processStartElapsedMs = android.os.Process.getStartElapsedRealtime()),
        )
    }

    /** "Open in Home Assistant" follows the device id Panel Assistant states, whether in a hello or a later push. */
    private val followStatedDevice: (Set<String>) -> Unit = { sections ->
        if (io.panelassistant.android.panelassistant.PanelAssistantHaFactsProtocol.DEVICE_ID in sections && !teardownBoundary.isStopping) {
            runtime().observe()?.value?.core?.maybeResolveHaLink()
        }
    }

    private fun refreshFilterApplied() {
        filterObserverPublication?.refreshApplied()
    }

    /** Publish each holder before binding can announce its first state to a live renderer. */
    fun installRuntimeHolders() {
        io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.addListener(followStatedDevice)
        filterObserverPublication?.let(PanelAssistantFilterObserverRuntime::install)
        HaNetworkPathRuntime.install(haNetworkPath)
        haExactEntityStream.bindNetworkPath(haNetworkPath)
        PathProbeRuntime.install(haPathProbe, haSocketClock)
        haExactEntityStream.bindPathProbe(haPathProbe)
        HaLifecycleRuntime.install(haLifecycle)
        BuiltinDashboard.onHaLifecycleChanged()
    }

    fun currentPanelAssistantTransportDemand(): PanelAssistantTransportDemand? =
        config.panelAssistantTransportDemand(panelAssistantHelloIdentity())

    private fun panelAssistantHelloIdentity() = PanelAssistantHelloIdentity(
        did = panelAssistantDiscoveryId(config.deviceUid),
        appVersion = BuildConfig.VERSION_NAME,
        appVersionCode = BuildConfig.VERSION_CODE,
        httpPort = config.httpPort,
    )

    /** Start, keep or stop native transport only on the successfully started, admitted service owner. */
    fun refreshPanelAssistantTransport() {
        if (!::panelAssistantTransport.isInitialized) return
        demandRefresh.refresh(::publishDemand)
    }

    /** Hand the transport its demand and tell the renderer whether a native session now watches Home Assistant. */
    fun publishDemand(demand: PanelAssistantTransportDemand?) {
        if (!teardownBoundary.isStopping) {
            panelAssistantTransport.replaceDemand(demand)
            if (HaLifecycleRuntime.setNativeWatching(haLifecycle, demand != null)) BuiltinDashboard.onHaLifecycleChanged()
        }
    }

    /** Close the transport and the stream, then clear this generation's runtime holders by identity. */
    fun close(closeOwner: (String, () -> Unit) -> Unit) {
        io.panelassistant.android.panelassistant.PanelAssistantHaFactsStore.removeListener(followStatedDevice)
        closeFilterObserverAdmission()
        if (::panelAssistantTransport.isInitialized) {
            closeOwner("Panel Assistant transport") { panelAssistantTransport.close() }
        }
        if (::haExactEntityStream.isInitialized) {
            closeOwner("HA exact entity stream") { haExactEntityStream.close() }
            // Identity-gated: a successor service may already have installed its own coordinator by
            // the time this (possibly deadline-late) teardown runs, and erasing it would blank the
            // successor's live tracking. Only when THIS service's installation was actually cleared
            // is the renderer poked, so a card rendering the dead state is re-read and hidden.
            if (HaLifecycleRuntime.uninstall(haLifecycle)) BuiltinDashboard.onHaLifecycleChanged()
            // Same identity gate for the network-path owner: a successor's installation survives a
            // late predecessor teardown, and only a real clearing re-pokes the chip to hide.
            if (::haNetworkPath.isInitialized && HaNetworkPathRuntime.uninstall(haNetworkPath)) {
                BuiltinDashboard.onHaLifecycleChanged()
            }
            // The echo probe is cleared under the same identity gate, and silently: it drives no
            // prominent surface, so nothing needs re-poking when it goes.
            if (::haPathProbe.isInitialized) PathProbeRuntime.uninstall(haPathProbe)
        }
    }

    /** Synchronous retirement; already-created document ports lose this exact service publication. */
    fun closeFilterObserverAdmission() {
        filterObserverPublication?.let(PanelAssistantFilterObserverRuntime::uninstall)
    }

    fun announcePanelAssistantRestart(scope: String, reason: String, expectedBackMs: Long) {
        if (!::panelAssistantTransport.isInitialized) return
        // One bounded acknowledgement chance before an already accepted restart or reboot tears down
        // the socket. The notice never decides whether the restart itself may proceed.
        try {
            kotlinx.coroutines.runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(300L) {
                    panelAssistantTransport.announceRestart(scope, reason, expectedBackMs).await()
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "restart notice failed; continuing the accepted restart", error)
        }
    }

    private companion object {
        const val TAG = PaneldService.TAG
    }
}
