package io.panelassistant.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.util.Log
import io.panelassistant.android.control.WifiDiagnosticAdmissionTracker
import io.panelassistant.android.http.ConfigDiscoverySuggestions
import io.panelassistant.android.http.PaneldServer
import io.panelassistant.android.http.ServerNetworkInputs
import io.panelassistant.android.metrics.FeatureCostOperation
import io.panelassistant.android.metrics.FeatureCostOutcome
import io.panelassistant.android.metrics.FeatureCosts
import io.panelassistant.android.util.LatestDispatcher
import io.panelassistant.android.util.LatestOperationPolicy
import io.panelassistant.android.util.LatestOperationTimeoutPolicy
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.ProfileRestartCoordinator
import io.panelassistant.android.util.ServiceRuntimeOwner
import io.panelassistant.android.util.awaitTrue
import io.panelassistant.android.util.submit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Values whose change replaces the network runtime's mDNS advertiser; a running state core and dispatcher are kept. */
internal data class NetworkRuntimeIdentity(
    internal val panelId: String,
    internal val friendlyName: String,
    internal val httpPort: Int,
)

internal data class ConfigOwnerRefreshPlan(
    val adaptiveBrightness: Boolean,
    val autoSleep: Boolean,
    val keepAwake: Boolean,
    val launcherHome: Boolean,
    val rendererTarget: Boolean,
    val camera: Boolean,
    val panelAssistantTransport: Boolean,
    val androidDeviceName: Boolean,
    val microphoneMute: Boolean,
    val cameraExposure: Boolean = false,
)

internal fun configOwnerRefreshPlan(changedKeys: Set<String>): ConfigOwnerRefreshPlan {
    val ha = setOf("ha_url", "ha_token", "ha_refresh_token", "ha_token_expiry", "ha_client_id", HaConnectionRoutes.EPOCH_KEY)
    return ConfigOwnerRefreshPlan(
        adaptiveBrightness = changedKeys.any(ha::contains),
        // The Area names the room whose presence and lights Auto sleep follows; an import or restore that
        // changes only the Area must refresh it as the Configure door does (noteAreaChanged).
        autoSleep = changedKeys.any((ha + setOf("panel_id", "ha_area", PresenceMode.KEY, "auto_sleep_touch_delay_seconds", ROOM_LIGHTS_PRESENCE_KEY, PRESENCE_LIGHT_SOURCES_PREF))::contains),
        keepAwake = "keep_awake" in changedKeys,
        launcherHome = changedKeys.any(setOf("launcher_package", "dashboard_package", "ha_url", SETUP_EVER_COMPLETED_PREF)::contains),
        rendererTarget = changedKeys.any((ha + setOf("dashboard_package", "home_dashboard"))::contains),
        // The master switch closes a live session on this lane too, not only on the watchdog tick.
        camera = "camera_enabled" in changedKeys,
        // The bias is read only when a capture request is built, so a live session must rebuild its request.
        cameraExposure = "camera_exposure" in changedKeys,
        panelAssistantTransport = "http_port" in changedKeys ||
            "dashboard_package" in changedKeys ||
            (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY && ("home_dashboard" in changedKeys || "dashboard_launch_path" in changedKeys)) ||
            changedKeys.any(ha::contains),
        // A rename from Home Assistant, the sidebar or the Configure page, or a restored name.
        androidDeviceName = "friendly_name" in changedKeys,
        // A mute set on the Configure page, by a bundle import or a restore reaches Home Assistant at once.
        microphoneMute = "microphone_mute" in changedKeys,
    )
}

internal fun nextLiveSettingRetryAttempt(currentAttempt: Int, maximumAttempts: Int = 3): Int? =
    (currentAttempt + 1).takeIf { it < maximumAttempts }

internal data class NetworkConfigurationSnapshot(
    val runtime: NetworkRuntimeIdentity,
    /** The credential generation, not the derived access token: a refresh must not look like a change. */
    val haLink: HaAuthOwner,
    val haRouteEpoch: Long = 0L,
)

/**
 * The service's network lane: it builds each network runtime (state core, command dispatcher and mDNS
 * advertiser), applies committed configuration to the running one or replaces it, replays and retries the
 * live-setting journal, and follows the default network. The service still holds the runtime owner itself,
 * whose start and shutdown are its own start-up and teardown.
 *
 * The service calls each hook at the point in its own build, start and teardown sequence where this
 * code ran before it moved here. Every constructor lookup is read when used, never captured: the
 * service creates this owner before any of them exists.
 */
internal class ServiceNetworkLane(
    private val service: Context,
    private val scope: CoroutineScope,
    private val teardownBoundary: ServiceTeardownBoundary,
    private val config: () -> Config,
    private val runtime: () -> ServiceRuntimeOwner<PaneldService.NetworkRuntime>,
    private val buildCore: () -> PanelStateCore,
    private val buildCommands: (PanelStateCore) -> PanelCommandDispatcher,
    private val recoveryRestart: () -> ProfileRestartCoordinator,
    private val mainHandler: () -> Handler,
    private val server: () -> PaneldServer,
    private val haLinks: () -> ServiceHaLinks,
    private val displayPower: () -> ServiceDisplay,
    private val controls: () -> ServiceSystemControls,
    private val deviceName: ServiceDeviceName,
    private val diagnostics: () -> ServiceDiagnostics,
    private val camera: () -> ServiceCamera,
    /** Has the Bluetooth scan look at its switch again. The service owns the scan, whatever runtime is current. */
    private val refreshBluetoothScan: () -> Unit,
) {
    private val reconfigureKeysLock = Any()
    private val pendingReconfigureKeys = linkedSetOf<String>()
    private val liveSettingRetryAttempts = mutableMapOf<String, Int>()
    private val scheduledLiveSettingRetries = mutableSetOf<String>()
    lateinit var liveSettingAuthority: LiveSettingAuthority
    lateinit var appliedNetworkConfiguration: NetworkConfigurationSnapshot
        private set
    // Default-network callback that nudges reconnects when the network returns (see registerNetworkCallback).
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private data class MdnsRevalidation(
        val observed: ServiceRuntimeOwner.Observation<PaneldService.NetworkRuntime>,
        val addresses: MdnsLanAddresses?,
    )
    private val mdnsRevalidation = LatestDispatcher.singleSlot<MdnsRevalidation>(
        threadName = "ha-paneld-mdns-revalidation",
        consume = { request ->
            val current = runtime().observe() ?: return@singleSlot
            if (current.generation != request.observed.generation || current.value !== request.observed.value) {
                return@singleSlot
            }
            current.value.mdns.start(request.addresses?.primary, request.addresses?.secondary)
        },
        onFailure = { failure -> Log.w(TAG, "mDNS revalidation failed", failure) },
    )
    private lateinit var mdnsRuntimeReconciler: MdnsRuntimeReconciler<PaneldService.NetworkRuntime>

    /** The live-setting journal, read once into memory. */
    fun readLiveSettingJournal(): LiveSettingAuthority = LiveSettingAuthority.persistent(
        service, PanelCommandDispatcher.APPLY_SETTING_KEYS,
        onLatePending = { key -> scheduleLiveSettingRetries(setOf(key)) },
    )

    /** The configuration the first runtime is built from. */
    fun captureConfiguration() {
        appliedNetworkConfiguration = currentNetworkConfigurationSnapshot()
    }

    /** The first runtime and the one lane that starts, reconfigures and stops it. */
    fun buildRuntime(): ServiceRuntimeOwner<PaneldService.NetworkRuntime> = ServiceRuntimeOwner(
        initial = buildNetworkRuntime(appliedNetworkConfiguration.runtime),
        threadName = "ha-paneld-runtime",
        onError = { operation, error -> Log.e(TAG, "runtime $operation failed", error) },
        onRecoverySaturated = {
            if (!teardownBoundary.isStopping && !recoveryRestart().request()) {
                Log.w(TAG, "runtime recovery restart is already scheduled")
            }
        },
        latestOperation = LatestOperationPolicy(
            name = "network-reconfigure",
            timeout = LatestOperationTimeoutPolicy(
                budgetMs = NETWORK_RECONFIGURE_BUDGET_MS,
                schedule = { task, delayMs -> mainHandler().postDelayed(task, delayMs) },
                cancel = mainHandler()::removeCallbacks,
                onTimeout = ::onNetworkReconfigureTimeout,
            ),
            operation = { performNetworkReconfigure(this) },
        ),
    ).also { mdnsRuntimeReconciler = MdnsRuntimeReconciler(it, ::revalidateMdns) }

    private fun buildNetworkRuntime(identity: NetworkRuntimeIdentity): PaneldService.NetworkRuntime {
        val core = buildCore()
        return PaneldService.NetworkRuntime(core, buildCommands(core), buildMdns(identity))
    }

    /**
     * One setting from the panel's own doors. The dispatcher is replaceable. If its command admission is
     * already draining, retain the persisted setting and replay it against the replacement before
     * reconfigure completes.
     */
    fun requestLiveSetting(key: String, value: String): LiveSettingRequestOutcome = requestLiveSetting(
        liveSettingAuthority, config(), { runtime().current().commands }, key, value, { controls().kiosk.apply(false) },
    ) { displayPower().refreshAutoSleepPresence() }

    /** Replay what the journal still holds to the runtime that has just started, and restore the navbar. */
    fun replayLiveSettings(commands: PanelCommandDispatcher) {
        liveSettingAuthority.replayKeysObserved(PanelCommandDispatcher.APPLY_SETTING_KEYS) { key, value, previous, fence ->
            replayLiveSettingObserved(commands, key, value, previous, fence)
        }
        // A failed queued mode stays authoritative. Otherwise restore durable intent through the
        // acknowledged command path, so a failed overlay attachment remains pending for retry.
        val restoredNavbarMode = config().navbarMode
        liveSettingAuthority.applyOrQueueOutcomeIf(
            key = "navbar_mode",
            value = restoredNavbarMode,
            previousValue = restoredNavbarMode,
            expected = {
                config().navbarMode == restoredNavbarMode &&
                    "navbar_mode" !in liveSettingAuthority.pendingSnapshot()
            },
        ) { key, value, previous -> applyLiveSettingObserved(commands, key, value, previous) }
        scheduleLiveSettingRetries(PanelCommandDispatcher.APPLY_SETTING_KEYS)
    }

    /** The runtime has published RUNNING: replay the topology callbacks saw while it could not be observed. */
    fun runtimeRunning() {
        mdnsRuntimeReconciler.runtimeRunning()
    }

    private fun buildMdns(identity: NetworkRuntimeIdentity): MdnsAdvertiser = MdnsAdvertiser(
        service,
        config(),
        runtimePanelId = identity.panelId,
        runtimeFriendlyName = identity.friendlyName,
    )

    /** Make the journalled desired value immediately visible/durable, but pass the previous value through
     * to transition-sensitive handlers. Transient HA-fed inputs intentionally have no persisted value. */
    private fun applyLiveSettingObserved(
        commands: PanelCommandDispatcher,
        key: String,
        value: String,
        previousValue: String? = null,
    ): LiveSettingApplication = applyLiveSetting(config(), commands, key, value, previousValue) { displayPower().refreshAutoSleepPresence() }

    private fun replayLiveSettingObserved(
        commands: PanelCommandDispatcher,
        key: String,
        value: String,
        previousValue: String?,
        fence: Long?,
    ): LiveSettingApplication {
        if (key != "auto_sleep" || fence == null) {
            return applyLiveSettingObserved(commands, key, value, previousValue)
        }
        return LiveSettingApplication.immediate(applyAutoSleepFencedReplay(
            fence = fence,
            currentGeneration = config().autoSleepGeneration,
            currentEnabled = config().autoSleep,
            persistOff = { generation ->
                config().setAutoSleepIf(expected = true, expectedGeneration = generation, on = false)
            },
            refreshController = { displayPower().refreshAutoSleepPresence() },
            applyBridge = { commands.convergeAutoSleep(expectedGeneration = fence, expectedValue = false) },
        ))
    }

    /**
     * Apply config the HTTP page has already written to [config], then rebuild the network runtime.
     */
    fun reconfigure(changedKeys: Set<String>) {
        enqueueReconfigure(changedKeys, resetLiveRetries = true)
    }

    private fun enqueueReconfigure(changedKeys: Set<String>, resetLiveRetries: Boolean) {
        synchronized(reconfigureKeysLock) {
            pendingReconfigureKeys += changedKeys
            if (resetLiveRetries) changedKeys.forEach { liveSettingRetryAttempts[it] = 0 }
        }
        if (configOwnerRefreshPlan(changedKeys).launcherHome) {
            controls().onLauncherHomeChanged {
                if (SETUP_EVER_COMPLETED_PREF in changedKeys && config().setupEverCompleted) {
                    server().requestTameReconcile()
                }
            }
        }
        when (runtime().requestLatest()) {
            ServiceRuntimeOwner.LatestAdmission.COALESCED ->
                FeatureCosts.registry.recordCoalesced(FeatureCostOperation.NETWORK_RECONFIGURE)
            ServiceRuntimeOwner.LatestAdmission.CLOSED ->
                FeatureCosts.registry.recordDropped(FeatureCostOperation.NETWORK_RECONFIGURE)
            ServiceRuntimeOwner.LatestAdmission.ACCEPTED -> Unit
        }
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.NETWORK_RECONFIGURE,
            runtime().pendingLatestCount(),
        )
    }

    internal fun performNetworkReconfigure(
        mutation: ServiceRuntimeOwner<PaneldService.NetworkRuntime>.LatestMutation,
    ) {
        val executionDeadline = mutation.deadline
        if (executionDeadline.remainingMs() <= 0L) return
        val changedKeys = synchronized(reconfigureKeysLock) {
            pendingReconfigureKeys.toSet().also { pendingReconfigureKeys.clear() }
        }
        val ownerRefresh = configOwnerRefreshPlan(changedKeys)
        // A committed configuration application starts a fresh comparison epoch while process-lifetime
        // startup evidence remains available in the same fixed-cardinality diagnostics projection.
        FeatureCosts.beginEpoch()
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.NETWORK_RECONFIGURE,
            runtime().pendingLatestCount(),
        )
        var cost: io.panelassistant.android.metrics.FeatureCostRegistry.Span? = null
        var obligationsCompleted = false
        try {
            val desired = currentNetworkConfigurationSnapshot()
            val replacementRequired =
                desired.runtime != appliedNetworkConfiguration.runtime || !mutation.isRunning
            val adaptiveSourceRestartRequired =
                replacementRequired || desired.haLink != appliedNetworkConfiguration.haLink ||
                    desired.haRouteEpoch != appliedNetworkConfiguration.haRouteEpoch
            val operation = if (replacementRequired) FeatureCostOperation.NETWORK_RECONFIGURE
                else FeatureCostOperation.CONFIG_LIVE_REFRESH
            val operationCost = FeatureCosts.registry.span(operation)
                .work(units = if (replacementRequired) 1 else 0)
            cost = operationCost
            if (ownerRefresh.adaptiveBrightness) {
                displayPower().refreshAdaptiveBrightnessInputs(restartSource = adaptiveSourceRestartRequired)
            }
            if (!replacementRequired) {
                val active = mutation.current
                val activeCommands = mutation.current.commands
                val replayKeys = liveSettingAuthority.pendingSnapshot().keys.intersect(changedKeys)
                if (replayKeys.isNotEmpty()) {
                    liveSettingAuthority.replayKeysObserved(replayKeys) { key, value, previous, fence ->
                        replayLiveSettingObserved(activeCommands, key, value, previous, fence)
                    }
                    scheduleLiveSettingRetries(replayKeys)
                }
                refreshLiveConfiguration(
                    active.core,
                    desired,
                    ownerRefresh = ownerRefresh,
                    resolveHaLink = desired.haLink != appliedNetworkConfiguration.haLink,
                    cost = operationCost,
                    changedKeys = changedKeys,
                )
                obligationsCompleted = true
                return
            }
            // Only mDNS carries the panel's name, id and port. A running runtime keeps its state core and
            // dispatcher and replaces the advertiser alone; a failed one is rebuilt whole.
            val advertiserOnly = mutation.isRunning
            val completed = mutation.replace(
                retire = { previous ->
                    // Start both retirement fences before awaiting either result. They share one monotonic
                    // budget; no locally reset phase timeout can accumulate beyond it.
                    val mdnsRetirement = previous.mdns.retire(executionDeadline)
                    val stateDrained = advertiserOnly || (previous.commands.stop(executionDeadline) and
                        previous.core.stop(executionDeadline))
                    val mdnsStopped = mdnsRetirement.awaitTrue(executionDeadline)
                    val withinDeadline = executionDeadline.remainingMs() > 0L
                    check(stateDrained && mdnsStopped && withinDeadline) {
                        "retiring network runtime did not prove cleanup " +
                            "(state=$stateDrained mdns=$mdnsStopped withinDeadline=$withinDeadline)"
                    }
                },
                build = { previous ->
                    if (advertiserOnly) previous.copy(mdns = buildMdns(desired.runtime))
                    else buildNetworkRuntime(desired.runtime)
                },
                start = { replacement ->
                    replacement.mdns.start()
                    replacement.core.maybeResolveHaLink()
                    if (!advertiserOnly) replacement.core.start()
                },
                complete = { replacement ->
                    liveSettingAuthority.replayKeysObserved(PanelCommandDispatcher.APPLY_SETTING_KEYS) { key, value, previous, fence ->
                        replayLiveSettingObserved(replacement.commands, key, value, previous, fence)
                    }
                    // Publish only the immutable configuration this concrete replacement consumed. A newer
                    // config can arrive while start() is blocked; retaining this older snapshot makes the
                    // conflated rerun replace/re-project again instead of mistaking that newer config for live.
                    refreshLiveConfiguration(
                        replacement.core,
                        desired,
                        ownerRefresh = ownerRefresh,
                        resolveHaLink = false,
                        cost = operationCost,
                        changedKeys = changedKeys,
                    )
                    Log.i(TAG, "reconfigured: panel=${desired.runtime.panelId}")
                },
            )
            if (!completed) {
                operationCost.outcome(FeatureCostOutcome.REJECTED)
                if (executionDeadline.remainingMs() > 0L) requestNetworkRecovery()
            } else {
                obligationsCompleted = true
                // A default-network callback can also land while replacement owns the unobservable
                // RECONFIGURING state. Reconcile its retained topology against the published successor.
                mdnsRuntimeReconciler.runtimeRunning()
            }
        } catch (e: InterruptedException) {
            cost?.outcome(FeatureCostOutcome.CANCELLED)
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            cost?.outcome(FeatureCostOutcome.FAILURE)
            Log.w(TAG, "network reconfigure failed", e)
            if (executionDeadline.remainingMs() > 0L) requestNetworkRecovery()
        } finally {
            if (obligationsCompleted && ownerRefresh.panelAssistantTransport) {
                runCatching { haLinks().refreshPanelAssistantTransport() }
            }
            if (!obligationsCompleted) synchronized(reconfigureKeysLock) {
                pendingReconfigureKeys += changedKeys
            }
            if (executionDeadline.remainingMs() <= 0L && !Thread.currentThread().isInterrupted) {
                cost?.outcome(FeatureCostOutcome.REJECTED)
            }
            cost?.close()
        }
    }

    internal fun scheduleLiveSettingRetries(attemptedKeys: Set<String>) {
        val remaining = liveSettingAuthority.pendingSnapshot().keys.intersect(attemptedKeys)
        val retryable = liveSettingAuthority.retryablePendingKeys()
        val retry = synchronized(reconfigureKeysLock) {
            attemptedKeys.minus(remaining).forEach(liveSettingRetryAttempts::remove)
            remaining.filterTo(linkedSetOf()) { key ->
                if (key !in retryable || key in scheduledLiveSettingRetries) return@filterTo false
                val next = nextLiveSettingRetryAttempt(liveSettingRetryAttempts[key] ?: 0)
                if (next == null) false else {
                    liveSettingRetryAttempts[key] = next
                    scheduledLiveSettingRetries += key
                    true
                }
            }
        }
        if (retry.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            try {
                kotlinx.coroutines.delay(1_000)
            } finally {
                synchronized(reconfigureKeysLock) { scheduledLiveSettingRetries.removeAll(retry) }
            }
            val stillPending = liveSettingAuthority.retryablePendingKeys().intersect(retry)
            if (stillPending.isNotEmpty()) enqueueReconfigure(stillPending, resetLiveRetries = false)
        }
    }

    private fun requestNetworkRecovery() {
        if (!teardownBoundary.isStopping) recoveryRestart().request()
    }

    private fun onNetworkReconfigureTimeout() {
        FeatureCosts.registry.setBacklog(
            FeatureCostOperation.NETWORK_RECONFIGURE,
            runtime().pendingLatestCount(),
        )
        requestNetworkRecovery()
    }

    private fun currentNetworkIdentity(): NetworkRuntimeIdentity =
        NetworkRuntimeIdentity(config().panelId, config().friendlyName, config().httpPort)

    private fun currentNetworkConfigurationSnapshot(): NetworkConfigurationSnapshot =
        config().synchronizedTransaction {
            NetworkConfigurationSnapshot(
                runtime = currentNetworkIdentity(),
                haLink = currentHaLinkIdentity(),
                haRouteEpoch = config().haRouteEpoch(),
            )
        }

    private fun currentHaLinkIdentity(): HaAuthOwner = config().haAuthSnapshot().stableOwner()

    private fun refreshLiveConfiguration(
        core: PanelStateCore,
        desired: NetworkConfigurationSnapshot,
        ownerRefresh: ConfigOwnerRefreshPlan,
        resolveHaLink: Boolean,
        cost: io.panelassistant.android.metrics.FeatureCostRegistry.Span,
        changedKeys: Set<String>,
    ) {
        if (resolveHaLink) {
            core.maybeResolveHaLink()
            cost.work(units = 1L)
        }
        appliedNetworkConfiguration = desired
        if (ownerRefresh.keepAwake) displayPower().applyKeepAwake()
        if (ownerRefresh.autoSleep) runCatching { displayPower().refreshAutoSleepPresence() }
        if (ownerRefresh.rendererTarget) {
            haLinks().haExactEntityStream.replaceHaLink(currentHaLinkIdentity(), config().haRouteEpoch())
            io.panelassistant.android.http.PerfReader.updateRendererTarget(
                RendererResolver.resolveControlTarget(config().dashboardPackage),
            )
        }
        if (ownerRefresh.camera) runCatching { camera().onEnabledChanged() }
        if (ownerRefresh.cameraExposure) runCatching { camera().onExposureChanged() }
        // A camera switch moved on the Configure page, by a bundle import or by provisioning must reach
        // Home Assistant too; otherwise its switch keeps a position the panel has already left.
        if (ownerRefresh.camera) runCatching { core.publishCameraState() }
        if (ownerRefresh.microphoneMute) runCatching { core.publishMicrophoneMuteState() }
        runCatching { core.publishConfigurationChanges(changedKeys) }
        if (ownerRefresh.androidDeviceName) deviceName.follow()
    }

    private fun revalidateMdns(
        observed: ServiceRuntimeOwner.Observation<PaneldService.NetworkRuntime>,
        addresses: MdnsLanAddresses?,
    ) {
        // One dedicated latest-value slot prevents callback bursts from saturating the workers.
        mdnsRevalidation.submit(MdnsRevalidation(observed, addresses))
    }

    /** Temporary (privacy) IPv6 addresses are marked so the advertiser can prefer a stable one. */
    private fun mdnsNetworkChanged(linkAddresses: List<android.net.LinkAddress>) {
        mdnsRuntimeReconciler.networkChanged(
            linkAddresses.map { it.address },
            linkAddresses.filter { it.flags and android.system.OsConstants.IFA_F_TEMPORARY != 0 }
                .mapTo(mutableSetOf()) { it.address },
        )
    }

    fun registerNetworkCallback() {
        if (netCallback != null) return
        val cm = service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            private var defaultNetwork: Network? = null
            private val wifiAdmission = WifiDiagnosticAdmissionTracker()

            private fun observeTransport(network: Network, capabilities: NetworkCapabilities?) {
                if (network != defaultNetwork) return
                if (!wifiAdmission.changed(diagnostics().wifiDiagnostics.admission(capabilities))) return
                diagnostics().wifiDiagnostics.invalidate()
                server().invalidateCapabilitySnapshot()
            }

            override fun onAvailable(network: Network) {
                defaultNetwork = network
                val capabilities = cm.getNetworkCapabilities(network)
                // Identity only: the outage tracker is told WHICH network arrived, never what this
                // synchronous snapshot thinks its transport is. That snapshot can predate the
                // authoritative onCapabilitiesChanged, and crediting an episode from it invents or
                // discards outages on stale information.
                diagnostics().wifiOutageTracker.onDefaultAvailable(network.hashCode().toLong())
                haLinks().panelAssistantTransport.nudge()
                observeTransport(network, capabilities)
                mdnsNetworkChanged(cm.getLinkProperties(network)?.linkAddresses.orEmpty())
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                if (network != defaultNetwork) return
                mdnsNetworkChanged(linkProperties.linkAddresses)
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (network == defaultNetwork) {
                    diagnostics().wifiOutageTracker.onTransportChanged(
                        network.hashCode().toLong(),
                        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
                    )
                }
                observeTransport(network, capabilities)
            }

            override fun onLost(network: Network) {
                if (network != defaultNetwork) return
                // Behind the identity guard, so a make-before-break handover never reads as an outage.
                diagnostics().wifiOutageTracker.onDefaultLost()
                observeTransport(network, null)
                mdnsRuntimeReconciler.networkLost()
                defaultNetwork = null
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }.onSuccess { netCallback = cb }
    }

    /** Stop following the default network and drain the mDNS revalidation worker within [deadline]. */
    fun closeNetworkCallback(deadline: MonotonicDeadline) {
        netCallback?.let { cb ->
            runCatching { (service.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)?.unregisterNetworkCallback(cb) }
            netCallback = null
        }
        if (!mdnsRevalidation.closeAndJoin(deadline.remainingMs())) {
            Log.w(TAG, "mDNS revalidation worker did not drain before service teardown")
        }
    }

    /** Close the one admission point of latest configuration work. */
    fun closeAdmission() {
        runtime().closeAdmission()
        FeatureCosts.registry.setBacklog(FeatureCostOperation.NETWORK_RECONFIGURE, 0)
    }

    /** What the HTTP surface asks of this lane. */
    fun serverInputs() = ServerNetworkInputs(
        onReconfigure = ::reconfigure,
        applySetting = ::requestLiveSetting,
        pressNetworkAdbOn = { origin -> pressNetworkAdbOn(runtime().current().commands, origin) },
        pendingLiveSettings = liveSettingAuthority::pendingSnapshot,
        stalledLiveSettings = liveSettingAuthority::pendingStalledSnapshot,
        onZigbeeJoinRetry = { runtime().current().commands.requestZigbeeJoin() },
        // Report the current advertiser rather than a startup snapshot: DHCP may not have completed
        // when the service began, and the operator needs to see a later failed/deferred advertisement.
        mdnsWarningProjection = {
            val health = runtime().current().mdns.health()
            mdnsHealthWarning(health) to mdnsHealthPresentation(health)
        },
        configDiscoverySuggestions = {
            val haDiscovery = runtime().current().mdns.discoverHaBaseUrlDetailed()
            ConfigDiscoverySuggestions(haUrl = haDiscovery.value, haDiscovery = haDiscovery)
        },
        door = { runCatching { runtime().current().commands }.getOrNull() },
        storedOutsideCommand = { channel ->
            // Not through the runtime: a rename replaces it, and nothing would tell the scan again afterwards.
            if (channel == "bluetooth_proxy") refreshBluetoothScan()
            runtime().observe()?.value?.core?.reconcile(channel)
        },
    )

    private companion object {
        const val TAG = PaneldService.TAG
        const val NETWORK_RECONFIGURE_BUDGET_MS = 15_000L
    }
}
