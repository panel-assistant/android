package io.panelassistant.android.http

import io.panelassistant.android.localEntityFilterWritesBlocked
import io.panelassistant.android.control.NavbarController
import io.panelassistant.android.navbarMode
import io.panelassistant.android.panelassistant.PanelAssistantBlobs
import io.panelassistant.android.panelassistant.PanelAssistantManageReply
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import org.json.JSONObject
import android.content.Context
import android.util.Log
import io.panelassistant.android.requiresOwnedHomeProof
import io.panelassistant.android.Config
import io.panelassistant.android.BuildConfig
import io.panelassistant.android.DiscoveryResult
import io.panelassistant.android.dashboardEntityLearningEnabled
import io.panelassistant.android.peersJson
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.backup.PanelBackup
import io.panelassistant.android.config.SettingsRegistry
import io.panelassistant.android.i18n.AppLocale
import io.panelassistant.android.i18n.CatalogueLoader
import io.panelassistant.android.i18n.Strings as AppStrings
import io.panelassistant.android.camera.AbsentCameraSurface
import io.panelassistant.android.camera.CameraSurface
import io.panelassistant.android.platform.PublicVendorMetadata
import io.panelassistant.android.platform.AndroidVendorSoftwareStore
import io.panelassistant.android.platform.PanelPermissionRepair
import io.panelassistant.android.util.GuardDbProcessAdmission
import io.panelassistant.android.control.withLiveZigbeeHealthLine
import io.panelassistant.android.control.CdpRelay
import io.panelassistant.android.control.CompanionDataOperationState
import io.panelassistant.android.control.DensityController
import io.panelassistant.android.control.FrameworkSizing
import io.panelassistant.android.control.InteractiveController
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.SystemController
import io.panelassistant.android.KioskAdminUi
import io.panelassistant.android.dashboard.CardCosts
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.device.DeviceProfile
import io.panelassistant.android.device.SuForm
import io.panelassistant.android.device.TameCandidate
import io.panelassistant.android.device.profile.PassiveProfileDraft
import io.panelassistant.android.device.profile.PassiveProfileReport
import io.panelassistant.android.device.profile.ProfileAdmin
import io.panelassistant.android.persistence.AppState
import io.panelassistant.android.setHaBaseUrl
import io.panelassistant.android.storage.StorageHealthRuntime
import io.panelassistant.android.storage.StorageHealthSnapshot
import io.panelassistant.android.util.CompanionInstaller
import io.panelassistant.android.util.LocalAdminEndpoint
import io.panelassistant.android.util.localIpv4
import io.panelassistant.android.util.localIpv6
import io.panelassistant.android.util.guardDbAppStaging
import io.panelassistant.android.util.HaLink
import io.panelassistant.android.util.Json
import io.panelassistant.android.storage.PanelStorageUsage
import io.panelassistant.android.storage.allocatableBytes
import io.panelassistant.android.storage.largestAppUpdateBytes
import io.panelassistant.android.util.AppInstaller
import io.panelassistant.android.util.GenerationSingleFlight
import io.panelassistant.android.util.InstallProgress
import io.panelassistant.android.util.RendererPreparationCoordinator
import io.panelassistant.android.panelassistant.PanelAssistantTransportPhase
import io.panelassistant.android.panelassistant.BackupReclaimAdmission
import io.panelassistant.android.panelassistant.PanelAssistantTransportProtocol
import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.Route
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.SecureRandom



class PaneldServer internal constructor(
    private val config: Config,
    private val cacheDir: File,
    private val scope: CoroutineScope,
    private val appContext: Context,
    diagnostics: ServerDiagnosticsInputs,
    private val profile: DeviceProfile,
    controls: ServerControlInputs,
    audio: ServerAudioInputs,
    network: ServerNetworkInputs,
    display: ServerDisplayInputs,
    // Fresh non-transient controller authorities for config export/diff/concurrency (touch sound,
    // network ADB and Zigbee intent). ManagementProjection owns the broader render/capability view.
    private val configLiveValues: () -> Map<String, String> = { emptyMap() },
    // Facts, live settings and availableWhen capabilities derived from one request-scoped observation.
    private val managementProjection: (PrivilegedRouteObservation) -> ManagementProjection,
    // Per-panel "HA-optimised" density + text-scale suggestions (DeviceProfile), or null.
    private val recommendedDensity: Int? = null,
    private val recommendedFontScale: Float? = null,
    // Vendor-taming: the profile's curated recommendations (the picker's "Recommended" group).
    private val tameProfileCandidates: List<TameCandidate> = emptyList(),
    // Repair a Companion server row with an empty internal_url (the HA 2026.7 "Missing Host header"
    // incident). False means the shared destructive-operation lane is busy.
    private val onRepairCompanionUrl: (() -> io.panelassistant.android.util.InstallOperationResult) -> Boolean = { false },
    // Install/update a managed component from the Install tab. name = companion;
    // action ∈ {update, reinstall}; version = a specific release tag to install (blank = channel newest).
    // Runs off-thread; progress is reported via InstallProgress. Injected by the service.
    private val onInstallComponent: (String, String, String) -> Boolean = { _, _, _ -> false },
    // The panels Panel Assistant states — powers the header panel switcher. Injected by the service; reads the
    // stored roster, called on Ktor IO threads.
    private val peers: () -> List<io.panelassistant.android.Peer> = { emptyList() },
    // Shared with the service startup path: serializes renderer config commit → atomic Companion borrow →
    // launch, and retries an interrupted built-in switch from its durable blank-URL state.
    private val rendererPreparation: RendererPreparationCoordinator,
    private val entityLearning: EntityLearningManager,
    private val haOAuthExchange: (String, String, String) -> HaLink.AuthorizationCodeExchange =
        HaLink::exchangeAuthorizationCode,
    private val companionDataOperationState: CompanionDataOperationState =
        CompanionDataOperationState.from(appContext),
    // Runtime-loadable profiles. Optional during staged integration so the existing service can keep
    // constructing the HTTP server before its repository/restart wiring lands; the tab then reports 503.
    private val profileAdmin: ProfileAdmin? = null,
    private val profileTemplate: () -> String? = { null },
    private val profileDeviceDraft: () -> PassiveProfileDraft? = { null },
    private val profileReport: () -> PassiveProfileReport? = { null },
    private val profileProbe: (String) -> PassiveProfileReport? = { null },
    private val onProfileRestart: () -> Boolean = { false },
    private val onWebViewRebind: () -> Boolean = { false },
    /**
     * Durable panel state was replaced underneath the running process. Live owners of that state
     * must re-read it before they write again, or a restore is silently overwritten by whatever
     * they were already holding in memory.
     */
    private val onDurableStateRestored: () -> Unit = {},
    /** The saved proximity calibrations a backup carries and a restore writes back. */
    private val proximityCalibrations: io.panelassistant.android.persistence.ProximityCalibrationCustody? = null,
    private val dashboardIssueCustody: io.panelassistant.android.persistence.DashboardIssueCustody? = null,
    private val profileRestartAllowed: () -> Boolean = { true },
    private val onProfileRestartAbort: (String) -> Boolean = { false },
    // Cheap process-local storage/database-health snapshot. The runtime starts at UNCHECKED, so
    // staged callers and tests that omit this provider retain an explicit, truthful initial state.
    private val storageHealth: () -> StorageHealthSnapshot = { StorageHealthRuntime.snapshot() },
    // Fresh observation uses the service's single serialized SQLite observation owner. Null means the
    // same-request probe stopped or was incomplete; refresh=1 then renders UNCHECKED, never stale health.
    private val refreshStorageHealth: suspend () -> StorageHealthSnapshot? = { null },
    // Camera trial (slice 3): one session owner shared by the snapshot route, /api/v1/status and
    // /api/v1/diag. A stable per-service instance rather than a lambda provider — unlike radioStatus
    // it is never reassigned on reconfigure, so no reconfigure-following indirection is
    // needed here. AbsentCameraSurface is the default so a board with no camera owner still compiles
    // and answers `absent` truthfully; the service wires the real session owner once profile.hasCamera.
    private val camera: CameraSurface = AbsentCameraSurface,
    private val permissionStatus: () -> Map<PanelPermissionRepair.Grant, PanelPermissionRepair.State>,
    // The native transport, for its restart notice on the health line and its phase and refusal on status.
    private val panelAssistantTransport: io.panelassistant.android.panelassistant.PanelAssistantTransportOwner? = null,
    /** The panel's own requests on that session, for moving its device between Areas. */
    private val panelAssistantRequests: io.panelassistant.android.panelassistant.PanelAssistantSessionRequests? = null,
    /** Read a bundled static asset (info.js / info.css) as text. */
    // Platform asset access; JVM HTTP hosts read the same bundled files from disk.
    private val asset: (String) -> String = { name ->
        appContext.assets.open(name).bufferedReader().use { it.readText() }
    },
    /** The named operations the routes below register as they mount (protocol section 20.3). */
    internal val manageTable: io.panelassistant.android.ManageTable = io.panelassistant.android.ManageTable(),
    /** The bundle Panel Assistant keeps for the sidebar (protocol section 20.5): the APK's assets. */
    private val bundleAssets: UiBundleAssets = UiBundleAssets.ofApk { appContext.applicationInfo.sourceDir },
    /** Whether this panel's system font replaces Roboto, so its own WebView's pages take the bundled face. */
    private val panelFontBundled: () -> Boolean = { io.panelassistant.android.PanelFont.bundled },
    /** The panel's own DNS host names, accepted by the Host guard alongside the operator's list. */
    private val ownHostNames: () -> Set<String> = OwnHostNames.android(appContext),
    private val wifiSetup: io.panelassistant.android.control.WifiSetupController =
        io.panelassistant.android.control.WifiSetupController.android(appContext),
) {
    private val sensors = diagnostics.sensors
    private val onProximityCalibration = diagnostics.onProximityCalibration
    private val logApp = diagnostics.logApp
    private val logSystem = diagnostics.logSystem
    private val systemLogAvailable = diagnostics.systemLogAvailable
    private val system = controls.system
    private val volume = controls.volume
    private val tame = controls.tame
    private val radioStatus = controls.radioStatus
    private val playAudio = audio.playAudio
    private val assistPipelines = audio.assistPipelines
    private val voiceTest = audio.voiceTest
    private val voiceDiagnostics = audio.voiceDiagnostics
    private val voiceMicrophone = audio.voiceMicrophone
    private val wakeClips = audio.wakeClips
    private val wakeWords = audio.wakeWords
    private val onWakeWordsChanged = audio.onWakeWordsChanged
    private val onReconfigure = network.onReconfigure
    private val applySetting = network.applySetting
    private val pressNetworkAdbOn = network.pressNetworkAdbOn
    private val pendingLiveSettings = network.pendingLiveSettings
    private val stalledLiveSettings = network.stalledLiveSettings
    private val onZigbeeJoinRetry = network.onZigbeeJoinRetry
    private val mdnsWarningProjection = network.mdnsWarningProjection
    private val configDiscoverySuggestions = network.configDiscoverySuggestions
    private val door = network.door
    private val storedOutsideCommand = network.storedOutsideCommand
    private val effectiveBrightness = display.effectiveBrightness
    private val screenOff = display.screenOff
    private val powerSafety = display.powerSafety
    private val freshPowerSafetyRepairCapability = display.freshPowerSafetyRepairCapability
    private val onRepairPowerSafety = display.onRepairPowerSafety
    private val autoBrightnessHttpApi = display.autoBrightnessHttpApi
    private val autoSleepHttpApi = display.autoSleepHttpApi

    /** The dispatcher the sidebar relay enters, as the stub's door does (protocol section 20.2). */
    internal fun manageDoor(): io.panelassistant.android.ManageDoor? = door()

    /** The stub's 410 answers, printed in `/diag` (protocol section 20.7). */
    private val goneCounts = GoneCounts()
    private val stubBlobs = StubBlobs(java.io.File(cacheDir, "ui-blobs"))

    /** The diag text, with the stub's 410 counts; `/diag`, `/api/v1/diag` and the `diag` read all answer it. */
    private fun diagText(): String =
        withLiveZigbeeHealthLine(managementObservations.diagStaleOk(), radioStatus()?.diagnosticLine())
            .trimEnd('\n') + "\n" + goneCounts.text()

    /** The report Ask the developer uploads: this panel, its diagnostics dump and its recent app log. */
    private fun supportReport(): String = PanelSupportReport.render(
        PanelSupportReport.details(
            appVersion = io.panelassistant.android.BuildConfig.VERSION_NAME,
            appBuild = io.panelassistant.android.BuildConfig.VERSION_CODE,
            panel = linkedMapOf(
                "name" to config.friendlyName,
                "profile" to profile.id,
                "manufacturer" to android.os.Build.MANUFACTURER,
                "model" to android.os.Build.MODEL,
                "android" to android.os.Build.VERSION.RELEASE,
                "sdk" to android.os.Build.VERSION.SDK_INT,
            ),
            diagnostics = ::diagText,
            logs = { logApp?.initialBacklog().orEmpty() },
        ),
    )

    private fun requestStrings(call: OpCall): AppStrings = resolvedRequestStrings(
        call = call,
        persistedLanguage = config.uiLanguage,
        deviceLanguageTag = java.util.Locale.getDefault().toLanguageTag(),
        allowPseudo = BuildConfig.DEBUG,
        catalogueLoader = catalogueLoader,
    )

    // Per-INSTALL build token (changes on every (re)install, not just a version bump) so an open info
    // page can auto-reload after the app is updated — even a same-version dev re-spin. /health carries it.
    private fun buildToken(): String =
        runCatching { appContext.packageManager.getPackageInfo(appContext.packageName, 0).lastUpdateTime.toString() }
            .getOrDefault(Config.VERSION)

    // Display sizing (density + text scale): su or the helper, else the app's own settings grants.
    private val density = DensityController(canSu = profile.appCanSu, app = FrameworkSizing(appContext))
    private val interactive = InteractiveController(
        canSu = profile.appCanSu,
        allowSuFallback = profile.suForm != SuForm.NONE,
        dashboardSnapshot = io.panelassistant.android.platform.BuiltinDashboardSnapshot(::effectiveDashboardIsBuiltin),
        displayAsleep = display.displayAsleep,
    )
    // On-panel config revision history (ring buffer) — written on every successful apply.
    private val revisions = RevisionStore(appContext.filesDir)
    private val performanceBindingSecret: String by lazy {
        val prefs = AppState.preferences(
            appContext,
            "performance-binding",
        )
        prefs.getString("secret", null)?.takeIf(::validPerformanceDeviceSecret) ?: run {
            val generated = ByteArray(32).also(SecureRandom()::nextBytes)
                .joinToString("") { "%02x".format(it) }
            if (prefs.edit().putString("secret", generated).commit()) generated else ""
        }
    }
    /**
     * The most recent Home Assistant discovery verdict, so `GET /setup` can explain a blank URL without
     * running a browse of its own. A poll must never start a ~4s multicast sweep; discovery happens on the
     * paths that already do it (the suggestion route) and leaves its result
     * here.
     */
    @Volatile private var lastHaDiscovery: DiscoveryResult = DiscoveryResult()

    private val haOAuth: HaOAuthRuntime = HaOAuthRuntime(
        config, { catalogueLoader }, haOAuthExchange, autoBrightnessHttpApi,
        { accepted, owner, epoch, ownerAuthorized ->
            // The sign-in settled its owner authorization when it started.
            acceptedConfigTransaction().applyAccepted(
                accepted, expectedHaAuthOwner = owner, expectedHaOAuthEpoch = epoch,
                haBindingOwnerAuthorized = ownerAuthorized, admit = { true },
            )
        },
        { setupState.setupNeedsUser() },
    )
    /** The clean-up's way to a staged WebView; its owner decides whether anything still needs it. */
    internal fun deleteUnusedWebViewStage(stage: java.io.File, stillEligible: () -> Boolean): Boolean? =
        webViewUpdate.deleteUnusedStage(stage, stillEligible)

    private val webViewUpdate by lazy {
        io.panelassistant.android.util.WebViewUpdate(
            scope,
            { profile.recommendedWebView?.let { spec ->
                io.panelassistant.android.device.profile.ProfileArtifacts.webViews.entries.firstOrNull { it.value == spec }?.key?.let { it to spec }
            } },
            io.panelassistant.android.util.AndroidWebViewUpdateIo(
                appContext,
                profile,
                panelId = { io.panelassistant.android.panelAssistantDiscoveryId(config.deviceUid) },
            ),
            requestRebind = { onWebViewRebind() },
            policy = { profile.webViewPolicy },
        )
    }

    private val setupState = SetupState(
        config, system, entityLearning, profile, appContext, haOAuth::pendingCount,
        { lastHaDiscovery }, { pageHealth.webViewOnce },
        ::effectiveDashboardIsBuiltin, scope, rendererPreparation, ::microphoneOffered,
    )
    // The process-wide loader the dashboard's chips also use, so the catalogue is parsed once per process.
    private val catalogueLoader: CatalogueLoader get() = sharedCatalogueLoader(appContext)
    private val pageHealth = PageHealth(appContext, config)
    private val pages get() = PageShell(config, catalogueLoader, { setupState.setupNeedsUser() }, ::buildToken, asset)

    /** One locale negotiation path for every localized human page and its hydration payload. */
    private fun requestStrings(call: ApplicationCall): AppStrings = resolvedRequestStrings(
        call = call,
        persistedLanguage = config.uiLanguage,
        deviceLanguageTag = java.util.Locale.getDefault().toLanguageTag(),
        allowPseudo = BuildConfig.DEBUG,
        catalogueLoader = catalogueLoader,
    )

    /** Carry admitted browser locale signals through the unfinished-journey redirect without changing
     * their precedence; see [unfinishedSetupLocation]. */
    private fun setupRedirectLocation(call: ApplicationCall): String = unfinishedSetupLocation(
        lang = call.request.queryParameters["lang"],
        haLang = call.request.queryParameters["ha_lang"],
        allowPseudo = BuildConfig.DEBUG,
    )
    private var listener: PaneldListener? = null
    private val inspectLock = Any()
    private val directConfigMutationLock = Any()
    @Volatile private var stopping = true
    private val haArea = HaAreaRuntime(
        config, scope, panelAssistantRequests, onAreaAdopted = autoSleepHttpApi::noteAreaChanged,
    ) { stopping }
    private val tameReconciliation = TameReconcileAuthority(config, tame) { stopping }
    private val remoteControlRoutes = RemoteControlRoutes(
        config = config,
        interactive = interactive,
        system = system,
        stepVolume = { volume.step(up = it) },
        stopping = { stopping },
        cacheScreenshot = { screenshots.store(it) },
    )
    private val clearStorageGate = GenerationSingleFlight()
    private val pendingApks = PendingUploadStore()

    internal fun operationRunning(): Boolean = ControlPlaneSessionOps.operationRunning(pendingApks)

    /** The control-route dependencies, the same for the HTTP routes and the Panel Assistant session. */
    private fun controlPlane() = controlPlaneDependencies(
        appContext, config, scope, pendingApks,
        playAudio, onInstallComponent,
        buildBackupArtifact = ::buildBackupArtifact,
        streamableBackup = { backupBuilder().streamable() },
        webViewPolicy = { profile.webViewPolicy },
        observeWebView = { io.panelassistant.android.util.AndroidWebViewUpdateIo.observe(appContext, profile.id) },
    ).copy(
        wakeWords = { wakeWords.takeIf { microphoneOffered() } },
        wakeWordsChanged = onWakeWordsChanged,
        restore = { call, fetched -> handleRestore(call, fetched) },
    )
    private val guardDbStaging = guardDbAppStaging(appContext)

    fun start() {
        stopping = false
        pendingApks.open()
        val listener = PaneldListener(
            scope, { config.httpPortRequest ?: config.httpPort },
            onBindFailure = { Log.e(TAG, "HTTP bind on :${config.httpPort} failed", it) },
            onBound = { port ->
                // Consumed by this start whether it got the requested port or fell back from it.
                if (this.listener == null && config.httpPortRequest != null) config.setHttpPortRequest(null)
                if (config.httpPort != port) {
                    config.httpPort = port
                    if (this.listener != null) onReconfigure(setOf("http_port"))
                }
            },
        ) { mount(this) }
        // Treat the bind as required startup, not a best-effort sidecar. A failure must close this
        // generation's admission and reach the service runtime owner, which records FAILED and prevents
        // a staged profile from being marked healthy without its management/control surface.
        try {
            listener.start(closeIngress = pendingApks::close)
            this.listener = listener
            haArea.startHaAreaConvergence()
            Log.i(TAG, "HTTP listening on :${config.httpPort}")
        } catch (e: Exception) {
            // HTTP is part of the service's required control plane. Propagate a bind/start failure to the
            // runtime owner so this generation becomes FAILED and a staged profile cannot be marked healthy.
            stopping = true
            Log.e(TAG, "HTTP bind on :${config.httpPort} failed", e)
            throw e
        }
    }
    internal fun mount(
        application: io.ktor.server.application.Application,
        directPeer: (ApplicationCall) -> String = { it.request.local.remoteAddress },
    ) {
        val restApiProof = RestApiProof()
        val health: (ApplicationCall?) -> String = { call ->
            val line = healthLine(config, appContext.packageName, ::buildToken, ::renderConfigConcurrencyHash) {
                panelAssistantTransport?.restartHealthToken().orEmpty()
            }
            if (call == null) line else restApiProof.healthLineWithChallenge(call, line, directPeer(call), config::restApiAuthorization)
        }
        with(application) {
            paneldRoot(
                allowedHosts = { config.httpAllowedHosts + ownHostNames() },
                setupNeedsUser = { setupState.setupNeedsUser() },
                setupRedirectLocation = ::setupRedirectLocation,
                localEntityEditsBlocked = { config.localEntityFilterWritesBlocked },
                restApiAuthorization = config::restApiAuthorization,
                restApiProof = restApiProof,
                directPeer = directPeer,
                goneCounts = goneCounts,
                requestStrings = ::requestStrings,
            ) {
                haCertificateRecoveryRoute(restApiProof, directPeer, config::restApiAuthorization, ::applyManagedSettings)
                serveOperations(manageTable)
                stubRoutes(
                    door = door,
                    blobs = stubBlobs,
                    health = { health(it) },
                    diag = { withContext(Dispatchers.IO) { diagText() } },
                    restApiOff = { config.restApiAuthorization().off },
                    directPeer = directPeer,
                    lanRead = { op, args ->
                        (op == "subscribe" || op == "unsubscribe" || manageTable[op]?.kind == io.panelassistant.android.ManageKind.READ) &&
                            admitsLanVisitRead(op, args)
                    },
                    observeRestApi = config::observeRestApiOptOut,
                )
                handBackHomeRoutes(handBackHomeDependencies(
                    config = config,
                    tameController = { tame },
                    profileKnownPackages = { tameProfileCandidates.mapTo(hashSetOf()) { it.pkg } },
                    setHome = { system.setHomeActivity(it, restoringHome = true) },
                    ownPackage = { appContext.packageName },
                    clearWebViewLaunchOptions = {
                        io.panelassistant.android.util.WebViewLaunchOptions.clearIfManaged(appContext) !=
                            io.panelassistant.android.util.WebViewLaunchOptionsCleanup.FAILED
                    },
                ))
                controlPlaneRoutes(controlPlane())
                guardDbBootstrapRoutes(
                    guardDbBootstrapDependencies(appContext, config, scope, pendingApks, guardDbStaging),
                )
                dashboardPageRoute(::requestStrings) { strings, embed -> dashboardPageHandler().html(strings, embed) }
                assetRoutes(asset, bundleAssets::bytes, panelFontBundled)
                // Tabbed multi-page shell consuming /api/v1.
                configurePageRoute(::requestStrings, { pages }) { strings, embedded, loopback -> configurePageHandler().body(strings, embedded, loopback && wifiSetup.capabilities().supported) }
                wifiPageRoute(wifiSetup, directPeer, ::requestStrings, { pages }, ::buildToken)
                setupPageRoute(::requestStrings, { pages }, ::buildToken)
                profilesPageRoute(::requestStrings, { pages }, ::buildToken) {
                    panelAssistantTransport?.status
                        ?.takeIf { it.phase == PanelAssistantTransportPhase.CONNECTED }
                        ?.session
                        ?.takeIf { PanelAssistantTransportProtocol.CAPABILITY_MANAGEMENT in it.capabilities }
                }
                installPageRoute(::requestStrings, { pages }) { strings -> installPageHandler().body(strings) }
                logsPageRoute(::requestStrings, { pages }, ::buildToken)
                entitiesPageRoute(::requestStrings, { pages }, { config.localEntityFilterWritesBlocked }) { config.dashboardEntityLearningEnabled && effectiveDashboardIsBuiltin() }
                // Self-contained REST API explorer (no Swagger-UI CDN bundle) + the OpenAPI spec it
                // renders — the spec also imports into Swagger/Postman for fleet tooling.
                apiPageRoute(::requestStrings, asset) { config.friendlyName }

                // ---- /api/v1 — the REST API; direct LAN access follows the owner's REST policy.
                // /play stays real at the root too for curl from Home Assistant automations. The stub above
                // serves the pages, both spellings of /health and /diag, /ui and /blob. ----
                route("/api/v1") {
                    profileAdmin?.let { admin ->
                        profileRoutes(
                            ProfileRouteDependencies(
                                admin = admin,
                                requestRestart = onProfileRestart,
                                restartAllowed = profileRestartAllowed,
                                abortPendingRestart = onProfileRestartAbort,
                                readOnly = ProfileRouteReadOnlyProviders(
                                    template = profileTemplate,
                                    deviceDraft = profileDeviceDraft,
                                    latestReport = profileReport,
                                    probe = profileProbe,
                                ),
                            ),
                        )
                    } ?: unavailableProfileRoutes()
                    healthRoute(health)
                    webViewRoutes(webViewUpdate, {
                        PublicVendorMetadata.from(AndroidVendorSoftwareStore.readState(appContext), config.profile?.vendorHomePackages.orEmpty())
                    })
                    configReadRoutes(
                        config = config,
                        values = ::configValues,
                        requestStrings = ::requestStrings,
                        schemaJson = { strings, ownerOnlyLocked ->
                            configValues().schemaJson(
                                strings,
                                liveCapabilities(managementObservations.snapStaleOk().caps), // learned eligibility is fail-closed and live
                                dashboardAutoHints(system, strings), // what blank ("auto") package fields resolve to → field placeholder
                                profile.manufacturer,
                                profile.model,
                                ownerOnlyLocked,
                                LocalAdminEndpoint.externalUrl(localIpv4(), localIpv6(), config.httpPort),
                            )
                        },
                        homeDashboards = { entityLearning.homeDashboardCatalog() },
                        gestures = {
                            io.panelassistant.android.gesture.gestureConfigJson(
                                io.panelassistant.android.gesture.PanelGestureRuntime.fleet(config),
                                sensors.hasProximity(),
                                entityLearning.gestureTargets(),
                            )
                        },
                        discover = { configDiscoverySuggestions() },
                        rememberDiscovery = { lastHaDiscovery = it },
                    )
                    installDirectConfigPostRoute()
                    haAreaRoutes(haArea::areaJson)
                    setupRoutes { setupState }
                    haOAuthRoutes(haOAuth.routes())
                    installConfigBundleRoutes()
                    // Restore a .hpb bundle (raw body; passphrase in the X-Backup-Passphrase header so it
                    // never lands in a query log). ?dry_run=1 decrypts + reports the contents WITHOUT writing.
                    // A real restore is DESTRUCTIVE (rewrites config; force-stops + rewrites the Companion DB).
                    ops { post("/restore") { handleRestore(call) } }
                    performanceRoutes(
                        admit = { admitActiveRead(it) },
                        perf = { PerfReader.touch(); PerfReader.json() },
                        cardCosts = {
                            CardCosts.measure(appContext.assets.open(CardCosts.ASSET).bufferedReader().use { it.readText() })
                        },
                        binding = { id -> performanceBindingJson(id, performanceBindingSecret, config.panelId, performanceWorkloadValues()) },
                    )
                    autoBrightnessRoutes(autoBrightnessHttpApi, { admitActiveRead(it) }, ::receiveEntityAdminJson)
                    autoSleepRoutes(autoSleepHttpApi, { admitActiveRead(it) }, ::receiveEntityAdminJson)
                    EntityRoutes(config, entityLearning) {
                        // The live renderer is singleTask. reloadDashboard marks a reload intent; onNewIntent sees the
                        // changed filter signature and rebuilds the WebView so document-start wiring is atomic.
                        if (effectiveDashboardIsBuiltin()) {
                            scope.launch {
                                runCatching {
                                    system.reloadDashboard(
                                        SystemController.BUILTIN_DASHBOARD,
                                        reason = "updating the entity filter",
                                    )
                                }
                            }
                        }
                    }.mount(this)
                    proximityRoutes(sensors::hasProximity, sensors::proximityJson, onProximityCalibration)
                    sensorValuesRoute(appContext, sensors, { volume }, { effectiveBrightness() })
                    voiceRoutes(
                        hasMicrophone = ::microphoneOffered,
                        microphone = {
                            voiceMicrophone()
                                ?: io.panelassistant.android.audio.MicrophoneStatus(
                                    liveCapabilities(managementObservations.snapStaleOk().caps).microphone,
                                )
                        },
                        voiceEnabled = { config.voiceEnabled },
                        assistPipelines = assistPipelines,
                        voiceTest = voiceTest,
                        wakeWords = wakeWords,
                        onWakeWordsChanged = onWakeWordsChanged,
                        voiceDiagnostics = voiceDiagnostics,
                        wakeClips = { wakeClips?.status()?.toString() },
                        centralVoice = { io.panelassistant.android.assist.CentralVoice.of(config) },
                    )
                    // LAN ha-paneld panels for the header panel switcher — a cheap, non-blocking snapshot of
                    // the live mDNS roster (a background listener keeps it converged + fresh; see browsePeers).
                    discoveryRoutes({ peersJson(peers()) }, { launchableAppsJson(appContext) })
                    dashboardHydrationRoute(::requestStrings) { strings -> dashboardPageHandler().json(strings) }
                    managementRoutes(
                        diagnostics = ::diagText,
                        status = { storage, nonce, homeProof, setupForeground ->
                            statusJson(storage, nonce, homeProof, setupForeground)
                        },
                        admitActiveRead = ::admitActiveRead,
                        refreshStorage = refreshStorageHealth,
                        cachedStorage = storageHealth,
                    )
                    loggingRoutes(logApp, logSystem, systemLogAvailable)
                    supportReportRoutes(report = ::supportReport) { body ->
                        PanelSupportReport.send(body, { panelAssistantTransport?.sendSupportReport(it) })
                    }
                    powerSafetyRoutes(
                        config, powerSafety,
                        powerSafetyAdvisory = { pageHealth.powerSafetyAdvisory(managementObservations.snapStaleOk().privilege, { profile.appCanSu }, powerSafety) },
                        onRepairPowerSafety, freshPowerSafetyRepairCapability,
                        snapInvalidate = ::snapInvalidate,
                    )
                    installationRoutes(appContext, config, profile, pendingApks)
                    radioRoutes(
                        status = radioStatus,
                        configured = { config.zigbeeRouterConfigured },
                        enabled = { config.zigbeeRouterEnabled },
                        join = onZigbeeJoinRetry,
                    )
                    rendererMaintenanceRoutes(
                        appContext, config, system, scope, clearStorageGate, { stopping },
                        { onRepairCompanionUrl { companionBackupOperations().repairInternalUrls() } },
                        invalidateCompanionObservation = { managementObservations.companionServerCache.invalidate() },
                    )
                    remoteControlRoutes { remoteControlRoutes }
                    screenshotRoutes(screenshots, { interactive.screenshot(SCREENSHOT_QUEUE_MS) }, screenOff, { admitActiveRead(it) })
                    cameraRoutes(camera)
                    apiSpecificationRoute(asset)
                    tameRoutes {
                        TameRoutes(
                            config = config,
                            tame = tame,
                            tameProfileCandidates = tameProfileCandidates,
                            requestTameReconcileAfterCommit = tameReconciliation::requestAfterCommit,
                            snapInvalidate = ::snapInvalidate,
                            requestStrings = ::requestStrings,
                            localizedHref = ::localizedHref,
                            respondInstallFormError = ::respondInstallFormError,
                        )
                    }
                    tameSuggestionRoutes(::requestStrings, ::admitActiveRead) {
                        tame.suggestionGroups(tameProfileCandidates, config.tameVendorPackages.toSet(), PerfReader.topNames())
                    }
                    displayRoutes(
                        appContext, profile, density, managementObservations.densityCache, recommendedDensity, recommendedFontScale,
                        privilegedSizing = { managementObservations.snapStaleOk().privilege.rootControlReady },
                        requestStrings = ::requestStrings,
                        snapInvalidate = ::snapInvalidate,
                        escapeHtml = ::esc,
                        localizedHref = ::localizedHref,
                    )
                    wifiRoutes(wifiSetup, directPeer)
                    debugInspectionRoutes(appContext, inspectLock) { stopping }
                }
            }
            browserNotFoundPage(::requestStrings)
        }
    }

    /**
     * Populate the dashboard's last-known observation after critical startup work has completed.
     * Binding the HTTP control plane itself remains free of privileged or hardware probes.
     * The caller supplies the existing IO scope so post-critical work can remain intentionally ordered.
     */
    internal fun prewarm() {
        storageUsage.snapshot()
        managementObservations.prewarm { config.setHaBaseUrl(it) }
    }

    /** True when every directly owned HTTP resource proves terminal. Ktor request jobs are children of
     * the service scope and are proved separately by the service's terminal scope drain. */
    fun stop(): Boolean {
        stopping = true
        wifiSetup.close()
        haArea.stop()
        return stopHttpOwners(
            closeOperationAdmission = clearStorageGate::close,
            closeUploadIngress = pendingApks::close,
            stopEngine = {
                listener?.stop()
                listener = null
            },
            // Serialize against an admitted start: teardown either prevents it or waits and then kills it.
            stopRelay = {
                synchronized(inspectLock) {
                    if (GuardDbProcessAdmission.maintenanceRequired()) {
                        CdpRelay.proveAbsentForGuardDbHandoff()
                    } else {
                        CdpRelay.proveAbsent() || CdpRelay.stop()
                    }
                }
            },
            drainTameMutations = { tameReconciliation.closeAndJoin(TAME_SHUTDOWN_MS) },
            drainRemoteControls = { remoteControlRoutes.closeAndJoin(REMOTE_CONTROL_SHUTDOWN_MS) },
            onIncomplete = { step, error ->
                if (error == null) Log.w(TAG, "$step cleanup did not complete")
                else Log.w(TAG, "$step cleanup failed", error)
            },
        )
    }

    private fun statusJson(
        storageSnapshot: StorageHealthSnapshot,
        databaseObservationNonce: String? = null,
        homeProofRequested: Boolean = false,
        setupForegroundRequested: Boolean = false,
        authenticated: Boolean = false,
    ): String {
        val management = managementObservations.snapStaleOk()
        val powerAdvisory = pageHealth.powerSafetyAdvisory(management.privilege, { profile.appCanSu }, powerSafety)
        val companion = managementObservations.companionServersStaleOk(config.dashboardPackage)
        val radio = radioStatus()
        val storage = HealthAudit.storage(storageSnapshot)
        val h = pageHealth.healthInputs()
        val findings = pageHealth.healthFindings(h, h.webView.display)
        val health = StatusHealth(
            findings, pageHealth::dashboardRecoveryState,
            mdnsWarningProjection,
        )
        return managementStatusJson(
            config, management, companion, powerAdvisory, radio, storage, health,
            { rendererAdmission(appContext, config, autoBrightnessHttpApi) }, camera::presentation, databaseObservationNonce,
            permissions = permissionStatus,
            proximity = sensors::proximityStatusJson,
            panelAssistantTransport = panelAssistantTransport?.facts(),
            homeProof = if (homeProofRequested) ({
                val proof = system.homeUiProof(config.dashboardPackage, KioskAdminUi.isVisible(),
                    requireOwnedHome = config.requiresOwnedHomeProof(setupForegroundRequested))
                homeUiProofJson(proof.state, proof.reason, proof.evidence)
            }) else null,
            english = catalogueLoader.strings(AppLocale.ENGLISH),
            includeVendorPackages = authenticated,
            deviceSetup = if (authenticated) deviceSetupStatus(appContext) { profile.screenOff.usesDeviceAdmin } else null,
            vendorSoftware = AndroidVendorSoftwareStore.readState(appContext),
            installedVersion = { PanelInfo.installedVersion(appContext, it) },
            profileId = { profile.id },
            webViewPolicy = { profile.webViewPolicy },
            webView = webViewUpdate::observe,
            screenLockSecure = system::screenLockSecure,
            backupFingerprint = { backupFingerprint() },
            storageUsage = storageUsage.snapshot(),
        )
    }

    private val storageUsage = PanelStorageUsage(appContext, scope, maxAppUpdateBytes = ::maxAppUpdateBytes) { stopping }

    /** The largest build of this app its current install route has room for; null when that is unknown. */
    private fun maxAppUpdateBytes(): Long? {
        // An operation in progress holds copies that it deletes when it ends.
        if (InstallProgress.running) return null
        val management = managementObservations.snapStaleOk()
        val copies = AppInstaller.selectInstallRoute(
            management.privilege.directSuReady, management.privilege.helperRootReady, management.confirmedSelfUpdate,
        ).apkCopies ?: return null
        val pending = pendingApks.pendingBytes()
        val allocatable = allocatableBytes(appContext, appContext.cacheDir) ?: return null
        return largestAppUpdateBytes(allocatable, copies, pending)
    }
    private val screenshots = ScreenshotCache(appContext.filesDir)

    // ---- dashboard snapshot (probe results) + hydration ---------------------------------------------
    //
    // Rendering `/` used to gather every root/probe value inline — ~8 serialized su round-trips
    // (zigbee status, CPU tier, network-ADB ×2, touch sound, `wm density` ×3, su presence), a 12+s
    // blank page on PX30 panels. The probes now funnel through ONE cached snapshot: `/` renders
    // whatever is last known instantly (placeholders on a cold start). Post-critical prewarm and stale
    // management endpoints all enter the same at-most-once-per-TTL, single-flight cache supplier.


    private val managementObservations = ManagementObservations(
        appContext, density, managementProjection,
        diagnosticReport = { management, termux ->
            managementDiagnosticReport(
                appContext, profile, management, radioStatus(), storageHealth(), powerSafety(),
                rendererAdmission(appContext, config, autoBrightnessHttpApi), camera.presentation(), termux,
                catalogueLoader.strings(AppLocale.ENGLISH),
                voice = io.panelassistant.android.assist.EffectiveVoice.of(config).let { effective ->
                    voiceDiagnosticLine(
                        config.voiceEnabled,
                        voiceMicrophone()
                            ?: io.panelassistant.android.audio.MicrophoneStatus(liveCapabilities(management.caps).microphone),
                        effective.wakeWords, effective.pipelines, config.voiceAudioSource,
                        config.voiceSensitivity, config.voiceMicGainDb, effective.stopWord,
                        config.voiceRequireSpeech.sorted().joinToString(","),
                    )
                },
                emmcWear = storageUsage.snapshot()?.emmc,
            )
        },
        scope = scope,
        isStopping = { stopping },
    )

    init {
        // The central groups judge availability on the capabilities last observed here, read without probing.
        config.observedCapabilities = { managementObservations.snapCache.peek()?.caps }
    }

    private fun dashboardRows() = DashboardRows(
        config, appContext, profile, system, sensors, camera, autoBrightnessHttpApi,
        effectiveBrightness = { effectiveBrightness() },
        volumePercent = { volume.getPercent() },
        liveCapabilities = ::liveCapabilities,
    )

    private fun dashboardAdvisories() = DashboardAdvisories(
        config, appContext, sensors, managementObservations, setupState, pageHealth,
        haSignInNeededForEffectiveDashboard = setupState::haSignInNeededForEffectiveDashboard,
        powerSafetyAdvisory = { privilege ->
            pageHealth.powerSafetyAdvisory(privilege, { profile.appCanSu }, powerSafety)
        },
        storageHealth = { storageHealth() },
        catalogueLoader = { catalogueLoader },
        radioStatus = radioStatus,
        dashboardRecoveryState = pageHealth::dashboardRecoveryState,
        appSizingReady = density::appSizingReady,
        profileId = { profile.id },
        webViewPolicy = { profile.webViewPolicy },
    )

    private fun dashboardPageHandler() = DashboardPageHandler(
        config, appContext, profile, camera, managementObservations, pageHealth, screenshots,
        dashboardRows(), dashboardAdvisories(), { pages }, ::buildToken,
        { rootReady -> interactive.screenshotReady(rootReady) },
    )

    private fun configurePageHandler() = ConfigurePageHandler(
        config, sensors, managementObservations, setupState,
        strategySelectorAllowed = { entityLearning.strategySelectorAllowed() },
        pageHealth = pageHealth,
        powerSafetyAdvisory = { privilege ->
            pageHealth.powerSafetyAdvisory(privilege, { profile.appCanSu }, powerSafety)
        },
        haSignInNeededForEffectiveDashboard = setupState::haSignInNeededForEffectiveDashboard,
        panelAssistantNeedsUpdate = {
            panelAssistantTransport?.status
                ?.takeIf { it.phase == PanelAssistantTransportPhase.CONNECTED }
                ?.session
                ?.let { it.haFacts == null && it.integrationVersion.startsWith("1.0.") } == true
        },
    )

    private fun installPageHandler() = InstallPageHandler(
        config, appContext, profile, managementObservations, pageHealth,
        tame, tameProfileCandidates, recommendedDensity, recommendedFontScale,
        appSizingReady = density::appSizingReady,
        catalogueLoader = { catalogueLoader },
        radioStatus = radioStatus,
        dashboardRecoveryState = pageHealth::dashboardRecoveryState,
        powerSafetyAdvisory = { privilege ->
            pageHealth.powerSafetyAdvisory(privilege, { profile.appCanSu }, powerSafety)
        },
    )

    private fun snapInvalidate() {
        managementObservations.snapInvalidate()
        // The Companion's address is read on a schedule only while it is the dashboard, so choosing it starts a read now.
        managementObservations.companionServersForRender(config.dashboardPackage)
    }

    internal fun invalidateCapabilitySnapshot() = managementObservations.invalidateCapabilitySnapshot()

    internal fun invalidateStorageHealthDiagnostics() = managementObservations.invalidateStorageHealthDiagnostics()

    internal fun lastPrivilegeObservation(): PrivilegedRouteObservation? = managementObservations.lastPrivilegeObservation()

    /** Ranged proximity is learned from live samples and can change between cached hardware probes.
     *  Overlay that cheap live fact so stale-while-revalidate can never expose wake UI for one request
     *  after eligibility is lost. Other capabilities retain their bounded cached probe semantics. */
    private fun microphoneOffered(): Boolean =
        liveCapabilities(managementObservations.snapStaleOk().caps).microphone.offered

    private fun liveCapabilities(cached: Capabilities): Capabilities =
        cached.copy(
            hasProximity = sensors.hasProximity(),
            // As described to Home Assistant, so an entity without a reading can still be unshared.
            hasLearnedProximity = sensors.learnedProximityState() ?: sensors.hasLearnedProximity(),
            hasRangedProximity = sensors.hasRangedProximity(),
            wakeClips = wakeClips?.isGranted == true,
        )


    private fun effectiveDashboardIsBuiltin(): Boolean =
        system.resolveDashboard(config.dashboardPackage) == SystemController.BUILTIN_DASHBOARD





    /**
     * Install the canonical direct-config mutation route. The optional capability provider is a narrow
     * JVM-test seam: production always uses the request-scoped management snapshot, while route tests can
     * avoid constructing Android sensor/probe owners without replacing either Ktor routing or this handler.
     */
    internal fun Route.installDirectConfigPostRoute(
        capabilityProvider: (() -> Capabilities)? = null,
    ) = ops {
        // Protocol section 20.3: POST /api/v1/config is the `settings` operation. Panel Assistant's session answers
        // its own `settings` against its allowlist before any request reaches this route.
        post("/config", name = "settings") { directConfigPost().handle(call, capabilityProvider) }
    }

    /** What Panel Assistant's screen view can do on this panel, stated in each hello. */
    internal fun screenAccess(builtinDashboard: Boolean): JSONObject =
        JSONObject().put("view", interactive.canView(builtinDashboard)).put("control", interactive.canControl())

    /** Health and status for the authenticated Panel Assistant session. */
    internal suspend fun managementSnapshot() = withContext(Dispatchers.IO) {
        io.panelassistant.android.panelassistant.PanelAssistantManagementSnapshot(
            healthLine(config, appContext.packageName, ::buildToken, ::renderConfigConcurrencyHash) { panelAssistantTransport?.restartHealthToken().orEmpty() },
            statusJson(storageHealth(), authenticated = true),
        )
    }

    internal suspend fun reclaimRequest(
        op: String,
        args: JSONObject,
        authenticated: HaApiSession,
        blobs: PanelAssistantBlobs,
        admit: BackupReclaimAdmission,
    ): PanelAssistantManageReply {
        val routes = controlPlane()
        if (op == "backup_reclaim_preview") {
            val refused = admit.run { null }
            if (refused != null) return reclaimRefused(refused)
            val carrier = blobs.forSession(authenticated) { admit.run { null } == null }
            return checkNotNull(ControlPlaneSessionOps.request(op, args, routes, carrier))
        }
        return reclaimDatabaseBackup(op, args, routes.supersededBackups(), blobs, authenticated, admit)
    }

    /**
     * The named requests Panel Assistant makes over its session (protocol section 20.3): `status`, and the
     * update and backup routes, whose bytes move through Panel Assistant's blob view with [auth]'s credential.
     * Null for a name this build does not serve.
     */
    internal suspend fun managementRequest(op: String, args: JSONObject, auth: HaApiSessionProvider): PanelAssistantManageReply? {
        if (op == "webview.observe") {
            val hasAck = args.has("ack_revision") || args.has("ack_panel_id")
            if (hasAck) {
                val revision = (args.opt("ack_revision") as? Number)?.takeUnless { it is Double || it is Float }?.toInt()
                val panelId = args.opt("ack_panel_id") as? String
                val answer = withContext(Dispatchers.IO) { webViewUpdate.acknowledgeMirror(revision, panelId) }
                val mapped = manageReplyFor(answer.status, answer.body, ContentType.Application.Json.toString(), emptyList())
                return PanelAssistantManageReply(mapped.outcome, mapped.code, answer.body)
            }
            return PanelAssistantManageReply(
                PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, withContext(Dispatchers.IO) { webViewUpdate.observe() },
            )
        }
        if (op == PanelAssistantTransportProtocol.MANAGE_RECOVERY_OBSERVE) return withContext(Dispatchers.IO) {
            io.panelassistant.android.panelassistant.PanelAssistantRecoveryObservation.reply(appContext) }
        if (op == "webview.install") {
            val requestId = args.opt("request_id") as? String
            val hash = args.opt("artifact_sha256") as? String
            // Home Assistant's copy carries only the bytes already pinned by this request's hash.
            val blob = args.opt("blob")?.takeUnless { it == JSONObject.NULL }?.let { raw ->
                val reference = io.panelassistant.android.panelassistant.PanelAssistantBlobs.reference(raw as? JSONObject, Long.MAX_VALUE)
                io.panelassistant.android.util.WebViewUpdate.Blob(
                    (raw as? JSONObject)?.opt("sha256") as? String ?: "", reference?.size,
                    reference?.let { { file -> io.panelassistant.android.panelassistant.PanelAssistantBlobs(auth).download(it, file) } },
                )
            }
            val answer = withContext(Dispatchers.IO) { webViewUpdate.install(requestId, hash, blob) }
            // The owner's own reason stays in the body; the reply code comes from the one status table.
            val mapped = manageReplyFor(answer.status, answer.body, ContentType.Application.Json.toString(), emptyList())
            return PanelAssistantManageReply(mapped.outcome, mapped.code, answer.body)
        }
        if (op == MANAGE_STATUS) {
            val body = withContext(Dispatchers.IO) {
                statusJson(storageHealth(), homeProofRequested = args.optBoolean("home_proof"), authenticated = true)
            }
            return PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, JSONObject(body))
        }
        if (op == PanelAssistantTransportProtocol.MANAGE_BUNDLE) return uploadUiBundle(args, PanelAssistantBlobs(auth), bundleAssets, buildToken(), cacheDir)
        if (op == "screenshot") {
            // No arguments: a cached picture is never asked for here. The picture moves as the relay's own do.
            return manageThroughDispatcher(op, JSONObject(), blobs = io.panelassistant.android.panelassistant.PanelAssistantRelayBlobs(
                PanelAssistantBlobs(auth), PanelAssistantBlobs.validToken(args.opt("blob_token")),
            ))
        }
        return ControlPlaneSessionOps.request(op, args, controlPlane(), PanelAssistantBlobs(auth))
            ?: manageThroughDispatcher(op, args)
    }

    /**
     * Every other name goes to the dispatcher's one table of named operations with Panel Assistant's origin
     * (protocol section 20.2), so the session and the stub's socket serve each read from one definition.
     * Bodies that must move as blobs are left to the session's own operations above. Null when no
     * dispatcher holds the name.
     */
    internal suspend fun managedProfileRequest(op: String, args: JSONObject, admit: () -> Boolean): PanelAssistantManageReply? {
        if (op != "profiles.managed_apply" && op != "profiles.managed_status") return null
        return manageThroughDispatcher(op, args, admit)
    }

    private suspend fun manageThroughDispatcher(
        op: String,
        args: JSONObject,
        managedAdmission: (() -> Boolean)? = null,
        blobs: io.panelassistant.android.ManageBlobs? = null,
    ): PanelAssistantManageReply? {
        val kind = manageTable[op]?.kind ?: return null
        // Panel Assistant changes this panel only through its own operations above and the settings allowlist
        // (protocol section 20.2); through this fall-through it may read, never command, except hand HOME back
        // before it removes the app from a panel whose ADB is closed.
        if (kind != io.panelassistant.android.ManageKind.READ && op != PanelAssistantTransportProtocol.MANAGE_HAND_BACK_HOME &&
            !(op == "profiles.managed_apply" && managedAdmission != null)
        ) {
            return PanelAssistantManageReply(
                PanelAssistantTransportProtocol.OUTCOME_REFUSED,
                io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_NOT_COMMANDABLE,
                null,
            )
        }
        val dispatcher = door() ?: return null
        val reply = kotlinx.coroutines.suspendCancellableCoroutine<io.panelassistant.android.ManageReply> { waiting ->
            dispatcher.manage(
                java.util.UUID.randomUUID().toString(), op, args, io.panelassistant.android.CommandOrigin.panelAssistant()
                    .withManagedProfileAdmission(managedAdmission ?: { false }),
                blobs = blobs,
            ) { answer -> if (waiting.isActive) waiting.resume(answer) {} }
        }
        if (reply.outcome == PanelAssistantTransportProtocol.OUTCOME_REFUSED &&
            reply.code == io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_UNKNOWN_COMMAND
        ) return null
        return PanelAssistantManageReply(reply.outcome, reply.code, reply.result)
    }

    /** Settings Panel Assistant writes over its session, through the Configure page's own validation. */
    internal suspend fun applyManagedSettings(settings: Map<String, String>, admit: () -> Boolean): String? =
        io.panelassistant.android.panelassistant.PanelAssistantManagedSettings.apply(
            settings,
            admit,
            validate = ::validateManagedSettings,
            commit = { accepted, admitted -> acceptedConfigTransaction().applyAccepted(accepted, admit = admitted) is ApplyAcceptedResult.Applied },
            centrallyManaged = { accepted ->
                io.panelassistant.android.assist.CentralVoice.refusedKeys(config, accepted)
            },
            ownGestures = { config.gestureOverrides },
            clearRendererOwn = ::clearRendererOwn,
        )

    /**
     * Reset, from Panel Assistant (`renderer_own_clear`, `system_own_clear`) or the Configure page: [key] leaves its
     * central group's own set under the store lock, whatever its value, and the panel takes the All panels value. Null
     * when done, and when [key] was not its own; `expired` when [admitted] withdrew; `failed` when the own set could
     * not be committed.
     */
    internal suspend fun clearRendererOwn(key: String, admitted: () -> Boolean): String? {
        val group = io.panelassistant.android.panelassistant.CentralGroup.of(key)
            ?: return io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_INVALID_VALUE
        val refused = config.synchronizedTransaction {
            when {
                !admitted() -> io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_EXPIRED
                !group.clearOwn(config, key) ->
                    io.panelassistant.android.panelassistant.PanelAssistantCommandProcessor.CODE_FAILED
                else -> null
            }
        }
        if (refused == null) reconcileRendererFleet()
        return refused
    }

    /** The Configure page's own admission for values Panel Assistant writes; null when it refuses them. */
    private fun validateManagedSettings(values: Map<String, String>): Map<String, String>? {
        val raw = io.ktor.http.Parameters.build { values.forEach { (key, value) -> append(key, value) } }
        return when (val result = normalizeConfigPostParameters(raw, liveCapabilities(managementObservations.snapStaleOk().caps), config.localEntityFilterWritesBlocked)) {
            is ConfigPostParameters.Ok -> result.values.names().associateWith { result.values[it].orEmpty() }
            is ConfigPostParameters.Bad -> null
        }
    }

    private val rendererReconcile = kotlinx.coroutines.sync.Mutex()

    /** Guards [rendererRetry] and [rendererRetries]. */
    private val rendererRetryLock = Any()

    /** The one pending pass after a value that could not be written yet; null when none is waiting. */
    private var rendererRetry: kotlinx.coroutines.Job? = null

    /** Passes retried in a row without one that left nothing waiting; sets the next wait. */
    private var rendererRetries = 0

    /**
     * Bring the central settings this panel follows, every group's ([io.panelassistant.android.panelassistant.CentralGroup]),
     * to Panel Assistant's values, one key per commit so one refusal never holds the others; each commit goes ahead only if the key is still due under the store lock (a
     * change made here meanwhile wins). Repeatable: with nothing due it writes nothing. Returns the keys written.
     *
     * A value refused for now (another panel operation holds configuration admission, or the store refused the
     * commit) is tried again by one background pass, so the panel still converges once that clears, with no new
     * apply or restart. A value no longer due is not a refusal: the change made here wins.
     */
    internal suspend fun reconcileRendererFleet(): List<String> {
        val (written, waiting) = rendererReconcile.withLock {
            val written = ArrayList<String>()
            var waiting = false
            val groups = io.panelassistant.android.panelassistant.CentralGroup
            // Nothing could be due even with every runtime capability present: no observation needed.
            val anyDue = groups.ALL.any { it.plan(config, groups.ASSUMED_PRESENT).isNotEmpty() }
            // The panel's real capabilities decide which keys it offers; a fresh observation when none is cached.
            // One that cannot be made now is waited for, like a refused value.
            val observed = if (!anyDue) null else try {
                withContext(Dispatchers.IO) { liveCapabilities(managementObservations.snapStaleOk().caps) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "central values wait for this panel's capabilities: $e")
                waiting = true
                null
            }
            val plan = if (observed == null) emptyList() else groups.ALL.flatMap { group ->
                group.plan(config, observed).map { (key, value) -> Triple(group, key, value) }
            }
            for ((group, key, value) in plan) {
                val result = try {
                    writeRendererFleetValue(group, key, value)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ApplyAcceptedResult.CompatibilityRefused(e.toString())
                }
                when (result) {
                    is ApplyAcceptedResult.Applied -> written += key
                    ApplyAcceptedResult.Stale -> Unit
                    null -> android.util.Log.w(TAG, "central value for $key refused by this panel's validation")
                    else -> {
                        waiting = true
                        android.util.Log.w(TAG, "central value for $key not applied yet: $result")
                    }
                }
            }
            written to waiting
        }
        synchronized(rendererRetryLock) {
            if (!waiting) rendererRetries = 0
            else if (rendererRetry?.isActive != true) {
                // Five seconds, doubling to a minute: a Configure save holds admission for well under a second, an
                // install or restore for minutes, and a minute bounds how long All panels waits after either ends.
                val wait = (rendererRetryFirstMs shl rendererRetries.coerceAtMost(4)).coerceAtMost(rendererRetryMaxMs)
                rendererRetries++
                rendererRetry = scope.launch {
                    kotlinx.coroutines.delay(wait)
                    synchronized(rendererRetryLock) { rendererRetry = null }
                    reconcileRendererFleet()
                }
            }
        }
        return written
    }

    /**
     * Write the All panels [value] of one central [key] only while it is still due, checked under the store lock at the
     * commit, holding configuration admission as every other writer does. Null when this panel's own validation refuses
     * it. A setting that is not live goes through the managed write's own commit, with its effects (a changed interface
     * language reaches the panel's pages; Panel notifications reloads the dashboard). A live key its group reconciles
     * through its handler (Keep ADB off) goes the same way, so the live handler runs as for a managed write: On closes
     * ADB and turns Network ADB off; an Off first passes the settings page's door, which gives a held lease back. Its
     * check is made at that commit; the live lane then stores the same value again before the handler runs. Every
     * other live key (dashboard theme, idle return, Hide Android system bars) takes effect from the stored value alone,
     * as Home Assistant's commands for them do (the renderer's preference listener; the idle check reads the minutes on
     * every tick), or once the scan is told (the Bluetooth proxy), so it is committed here, guarded, and its entity
     * state reported again: the live-apply lane would write it after the check, unguarded.
     */
    private suspend fun writeRendererFleetValue(
        group: io.panelassistant.android.panelassistant.CentralGroup,
        key: String,
        value: String,
    ): ApplyAcceptedResult? {
        val accepted = validateManagedSettings(mapOf(key to value)) ?: return null
        val normalized = accepted[key] ?: value
        if (key in group.reconcileOnWorker) return convergeOnWorker(group, key, normalized)
        if (key !in SettingsRegistry.liveApplyKeys() || key in group.reconcileThroughHandler) {
            if (key in group.reconcileThroughHandler) {
                // The door has side effects (it writes the value, gives the lease back, clears an explicit Off): it runs
                // only while this reconcile owns configuration admission and the value is still due. Either refused,
                // nothing happens here and the retry tries again.
                val ticket = io.panelassistant.android.util.InstallProgress.startConfigMutation()
                    ?: return ApplyAcceptedResult.CompatibilityRefused("Another panel operation is running. Try again when it finishes.")
                val opened = try {
                    withContext(Dispatchers.IO) {
                        if (!config.synchronizedTransaction { group.stillDue(config, key, normalized) }) {
                            return@withContext null
                        }
                        io.panelassistant.android.control.liveOwnerDoor(config, key, normalized)
                    }
                } finally {
                    io.panelassistant.android.util.InstallProgress.finishConfigMutation(ticket)
                } ?: return ApplyAcceptedResult.Stale
                if (!opened) return ApplyAcceptedResult.CompatibilityRefused("$key: the held ADB lease was not given back")
            }
            return acceptedConfigTransaction().applyAccepted(accepted) { group.stillDue(config, key, normalized) }
        }
        val spec = requireNotNull(SettingsRegistry.spec(key))
        val ticket = io.panelassistant.android.util.InstallProgress.startConfigMutation()
            ?: return ApplyAcceptedResult.CompatibilityRefused("Another panel operation is running. Try again when it finishes.")
        val result = try {
            withContext(Dispatchers.IO) {
                config.synchronizedTransaction {
                    when {
                        !group.stillDue(config, key, normalized) -> ApplyAcceptedResult.Stale
                        !config.commitRaw(spec, normalized) -> ApplyAcceptedResult.CommitFailed
                        else -> ApplyAcceptedResult.Applied(listOf(key), emptyList())
                    }
                }
            }
        } finally {
            io.panelassistant.android.util.InstallProgress.finishConfigMutation(ticket)
        }
        if (result is ApplyAcceptedResult.Applied) storedOutsideCommand(io.panelassistant.android.settingConflationKey(key))
        return result
    }

    /** [writeRendererFleetValue] for a key with hardware behind it: its handler applies and stores it on the command worker. */
    private suspend fun convergeOnWorker(
        group: io.panelassistant.android.panelassistant.CentralGroup,
        key: String,
        value: String,
    ): ApplyAcceptedResult {
        val ticket = io.panelassistant.android.util.InstallProgress.startConfigMutation()
            ?: return ApplyAcceptedResult.CompatibilityRefused("Another panel operation is running. Try again when it finishes.")
        val result = try {
            withContext(Dispatchers.IO) {
                door()?.applyCentral(key, value) { config.synchronizedTransaction { group.stillDue(config, key, value) } }
            }
        } finally {
            io.panelassistant.android.util.InstallProgress.finishConfigMutation(ticket)
        }
        return when (result) {
            io.panelassistant.android.panelassistant.PanelAssistantCommandResult.Applied -> ApplyAcceptedResult.Applied(listOf(key), emptyList())
            io.panelassistant.android.panelassistant.PanelAssistantCommandResult.Superseded -> ApplyAcceptedResult.Stale
            else -> ApplyAcceptedResult.CompatibilityRefused("$key did not take effect")
        }
    }

    private fun directConfigPost() = acceptedConfigTransaction().directPost(
        directConfigMutationLock = directConfigMutationLock,
        autoSleepHttpApi = autoSleepHttpApi,
        autoBrightnessHttpApi = autoBrightnessHttpApi,
        onboarding = DirectConfigOnboarding(config),
        capabilities = { liveCapabilities(managementObservations.snapStaleOk().caps) },
        chooseHaArea = { haArea.choose(it) },
        pressNetworkAdbOn = pressNetworkAdbOn ?: { applySetting("network_adb", "true") },
        clearRendererOwn = ::clearRendererOwn,
    )


    /** Startup/reconfigure wake-up. Config commits use [TameReconcileAuthority.requestAfterCommit] under the lock. */
    fun requestTameReconcile(): Boolean = config.synchronizedTransaction {
        tameReconciliation.requestAfterCommit()
    }



    private fun configValues() = ConfigValueProjection(
        config = config,
        configLiveValues = { configLiveValues() },
        renderedLiveValues = { managementObservations.snapStaleOk().live },
        pendingLiveSettings = { pendingLiveSettings() },
        stalledLiveSettings = { stalledLiveSettings() },
        proximityJson = { sensors.proximityJson() },
        powerSafetyJson = { PowerSafetyPresentation.json(pageHealth.powerSafetyAdvisory(managementObservations.snapStaleOk().privilege, { profile.appCanSu }, powerSafety)) },
        haAreaCatalogJson = { haArea.haAreaCatalogJson() },
        networkAdbExternal = managementObservations::networkAdbExternal,
        gestureActions = {
            val caps = managementObservations.snapStaleOk().caps
            io.panelassistant.android.gesture.PanelGestures.performedActions(
                ownDashboard = effectiveDashboardIsBuiltin(), speaker = caps.hasSpeaker, microphone = caps.microphone.offered,
                overlayNavbar = config.navbarMode in NavbarController.OVERLAY_MODES,
            )
        },
    )




    // ---- config bundles (export / validated import) + on-panel revision history ----------------




    private fun renderConfigConcurrencyHash(): String =
        configValues().concurrencyHash()



    internal fun Route.installConfigBundleRoutes() {
        configBundleRoutes {
            ConfigBundleRoutes(
                config = config,
                revisions = revisions,
                values = configValues(),
                transaction = acceptedConfigTransaction(),
                planEntityBackup = ::planEntityBackup,
                capabilities = { liveCapabilities(managementObservations.snapCache.get().caps) },
            )
        }
    }


    internal fun onPanelLocalAccountCommitted() {
        entityLearning.onTargetConfigurationChanged()
        onReconfigure(setOf("ha_url", "ha_token", "ha_refresh_token", "ha_client_id"))
        if (effectiveDashboardIsBuiltin()) {
            system.reloadDashboard(SystemController.BUILTIN_DASHBOARD, reason = "applying your settings")
        }
    }

    private fun acceptedConfigTransaction() = AcceptedConfigTransaction(
        config = config,
        revisions = revisions,
        rendererPreparation = rendererPreparation,
        system = system,
        values = configValues(),
        applySetting = { key, value -> applySetting(key, value) },
        onEntityTargetChanged = { entityLearning.onTargetConfigurationChanged() },
        setEntityLearningEnabled = { entityLearning.setEnabled(it) },
        effectiveDashboardIsBuiltin = ::effectiveDashboardIsBuiltin,
        requestTameReconcileAfterCommit = tameReconciliation::requestAfterCommit,
        snapInvalidate = ::snapInvalidate,
        onReconfigure = { onReconfigure(it) },
    )

    // ---- Full panel backup / restore (device-state bundle) ------------------------------------------
    //
    // A backup bundle = ha-paneld config (all settable keys incl. secrets) + optionally the HA Companion's
    // login files (its HomeAssistantDB carries HA access/refresh tokens). Sealed when a passphrase is
    // supplied; an explicit, prominently warned plaintext export remains supported for local recovery.
    // Companion capture/restore needs su; the SELinux context matters (per-app MLS categories), so restore
    // reapplies the LIVE dir's owner uid + context rather than trusting restorecon.

    // Deliberately NOT the -wal/-shm sidecars: capture checkpoints the WAL into the main DB first, so the
    // single HomeAssistantDB file is complete. Writing back a STALE -wal/-shm makes SQLite discard it and
    // lose the login (the `servers` row lives in the WAL until a checkpoint) — validated the hard way.
    private fun companionBackupOperations() = CompanionBackupOperations(
        installedCompanionPackage = { CompanionInstaller.installedPkg(appContext) },
        cacheDir = cacheDir,
        ensureCompanionHelper = managementObservations::ensureCompanionHelper,
        companionDataOperationState = companionDataOperationState,
        scope = scope,
        config = config,
        system = system,
    )

    private fun buildBackupArtifact(request: CompanionBackupRequest, passphrase: String): PanelBackup.Artifact =
        backupBuilder().build(request, passphrase)

    private val backupFingerprintMemo = BackupFingerprint.Memo()

    /** What the status reports as `backup.fingerprint`; null leaves it out. */
    private var backupFingerprint: () -> String? = { backupBuilder().fingerprint(backupFingerprintMemo) }

    private fun backupBuilder() =
        PanelBackupBuilder(
            appContext = appContext,
            config = config,
            cacheDir = cacheDir,
            configLiveValues = configLiveValues,
            effectiveValue = { spec, live -> configValues().effectiveValue(spec, live) },
            profileAdmin = profileAdmin,
            captureCompanion = companionBackupOperations()::capture,
            wakeWords = wakeWords,
            calibrations = calibrationCustody(),
            dashboardIssues = issueCustody(),
        )

    private fun calibrationCustody() = proximityCalibrations
        ?: io.panelassistant.android.persistence.CatalogProximityCalibrationCustody(appContext)

    private fun issueCustody() = dashboardIssueCustody
        ?: io.panelassistant.android.persistence.CatalogDashboardIssueCustody(appContext)

    private suspend fun handleRestore(call: OpCall, fetched: FetchedRestoreBody? = null) {
        val executor = AcceptedConfigTransaction.restoreExecutor(
            appContext = appContext,
            config = config,
            transaction = ::acceptedConfigTransaction,
            capabilities = { liveCapabilities(managementObservations.snapCache.get().caps) },
            restoreCompanion = { companionBackupOperations().restore(it) },
            profileAdmin = profileAdmin,
            onProfileRestart = { onProfileRestart() },
            onProfileRestartAbort = { onProfileRestartAbort(it) },
            onDurableStateRestored = { onDurableStateRestored() },
            onWakeWordsChanged = { onWakeWordsChanged() },
            calibrations = calibrationCustody(),
            dashboardIssues = issueCustody(),
        )
        RestoreRoutes(
            cacheDir = cacheDir,
            config = config,
            reader = BackupArchiveReader(cacheDir) { CompanionInstaller.installedPackages(appContext) },
            profileAdmin = profileAdmin,
            ensureCompanionHelper = managementObservations::ensureCompanionHelper,
            companionHelperReady = { managementObservations.companionHelperCache.get() },
            capabilities = { liveCapabilities(managementObservations.snapCache.get().caps) },
            scope = scope,
            executor = executor,
            wakeWords = wakeWords,
            configLiveValues = configLiveValues,
            pendingLiveSettings = pendingLiveSettings,
        ).handle(call, fetched)
    }







    private fun performanceWorkloadValues(): Map<String, String> {
        val live = managementObservations.snapStaleOk().live
        return PERFORMANCE_WORKLOAD_KEYS.associateWith { key ->
            effectiveSettingValue(config, requireNotNull(SettingsRegistry.spec(key)), live)
        }
    }

    companion object {
        /** The catalogue loader the HTTP routes resolve request strings from: the process-wide one. */
        internal fun sharedCatalogueLoader(context: Context): CatalogueLoader = CatalogueLoader.assets(context)

        /** The session name for `GET /api/v1/status` (protocol section 20.3); `args.home_proof` adds the HOME proof. */
        internal const val MANAGE_STATUS = "status"
        private const val TAG = "ha-paneld/http"
        /** How long a picture request waits for one already being taken, such as Home Assistant's camera refresh. */
        private const val SCREENSHOT_QUEUE_MS = 5_000L
        private const val TAME_SHUTDOWN_MS = 5_000L
        private const val REMOTE_CONTROL_SHUTDOWN_MS = 5_000L

        /** Keys routed through [applySetting] after an HTTP persistence commit, declared by the registry. */
        internal val HTTP_LIVE_KEYS = SettingsRegistry.liveApplyKeys()

        /** HTML pages that follow the panel into guided setup while it is waiting on a person. `/setup`
         *  itself, the API, assets and the OAuth callback are deliberately absent. */
        internal val WIZARD_REDIRECT_PAGES = setOf(
            "/", "/configure", "/install", "/api",
        ) + if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) emptySet() else setOf("/entities")



        internal const val MAX_PLAY_BODY_BYTES = 16L * 1024L
        internal const val MAX_CONFIG_POST_BODY_BYTES = 256L * 1024L

        /** The first wait before a central renderer value refused for now is tried again; it doubles per retry. */
        @Volatile internal var rendererRetryFirstMs = 5_000L

        /** The longest wait between those retries. */
        @Volatile internal var rendererRetryMaxMs = 60_000L
        internal const val MAX_SMALL_FORM_POST_BODY_BYTES = 16L * 1024L
        internal const val MAX_CONFIG_IMPORT_BYTES = 1L * 1024L * 1024L
        internal const val MAX_APK_UPLOAD_BYTES = 256L * 1024L * 1024L

    }
}
