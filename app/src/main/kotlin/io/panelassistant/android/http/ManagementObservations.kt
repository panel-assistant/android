package io.panelassistant.android.http

import android.content.Context
import android.util.Log
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.CompanionDb
import io.panelassistant.android.control.DensityController
import io.panelassistant.android.control.PrivilegedRouteObservation
import io.panelassistant.android.control.observePrivilegedRoutes
import io.panelassistant.android.util.AccessDenialMemo
import io.panelassistant.android.util.BundledHelperInstaller
import io.panelassistant.android.util.Cached
import io.panelassistant.android.util.CompanionInstaller
import io.panelassistant.android.util.ConfirmedSelfInstaller
import io.panelassistant.android.util.GuardDbMaintenance
import io.panelassistant.android.util.HelperClient
import io.panelassistant.android.control.Su
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.bundledHelperIsCanonical
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** The service's existing management caches; refresh jobs remain children of its HTTP scope. */
internal class ManagementObservations(
    private val appContext: Context,
    private val density: DensityController,
    private val managementProjection: (PrivilegedRouteObservation) -> ManagementProjection,
    private val diagnosticReport: (ManagementSnapshot, () -> TermuxBridgeProbe.State) -> String,
    private val scope: CoroutineScope,
    private val isStopping: () -> Boolean,
    /** The snapshot, density and diagnostics caches' clock; a test freezes it so a seeded snapshot outlives a slow run. */
    nowMs: () -> Long = Cached.MONOTONIC_MS,
    /** su as these status reads see it: only what root actions already observed, never a fresh probe. */
    private val root: RootShell = Su,
    private val helperRootProbe: () -> Boolean = HelperClient::available,
    /** How long a request waits for a new diagnostics report before it gets the last one. */
    private val diagWaitMs: Long = DIAG_WAIT_MS,
) {
    // The density trio is shared with the Configure tab's Display card (the bulk of ITS slow render).
    val densityCache = Cached(DENSITY_TTL_MS, nowMs) { density.observeSizing() }
    val companionHelperCache = Cached(SU_TTL_MS) {
        val companionSupported = HelperClient.supportsCompanionData()
        val bundledBuildMatches = HelperClient.matchesBundledHelper()
        bundledHelperIsCanonical(
            bundledBuildMatches = bundledBuildMatches,
            companionSupported = companionSupported,
            guardSupported = companionSupported && bundledBuildMatches && GuardDbMaintenance.client.supported(),
        )
    }
    fun ensureCompanionHelper(): Boolean {
        val result = BundledHelperInstaller.ensureCurrent(appContext)
        val ready = result in setOf(
            BundledHelperInstaller.Result.ALREADY_CURRENT,
            BundledHelperInstaller.Result.INSTALLED,
        )
        if (result == BundledHelperInstaller.Result.REPROVISION_REQUIRED) {
            Log.w(TAG, "root helper reprovision required: ${BundledHelperInstaller.lastReason ?: "no reason recorded"}")
        }
        if (ready) companionHelperCache.invalidate()
        return ready
    }
    // One servers-table read supplies both the header URL fallback and repair warning. Warm routes use
    // stale-while-revalidate so an expired SQLite observation never blocks rendering.
    val companionServerCache: Cached<CompanionDb.ServerObservation> by lazy {
        Cached(COMPANION_URL_TTL_MS) {
            val observed = if (root.observedUsable()) {
                CompanionDb.observeServers(appContext, root)
            } else if (CompanionInstaller.installedPkg(appContext) == null) {
                CompanionDb.ServerObservation.EMPTY
            } else {
                CompanionDb.ServerObservation.UNKNOWN
            }
            CompanionDb.retainLastKnownServerObservation(companionServerCache.peek(), observed)
        }
    }

    /** Polled with every management snapshot (Panel Assistant status, dashboard, diagnostics), so it starts
     *  no root process: su is the last outcome root actions observed, the helper answers PING. */
    fun privilegeObservation(): PrivilegedRouteObservation = observePrivilegedRoutes(
        directSuProbe = root::observedUsable,
        helperRootProbe = helperRootProbe,
    ).also { AccessDenialMemo.app.onCapabilitySignal(listOf(it.directSuReady, it.helperRootReady)) }

    val termuxBridgeCache = Cached(SNAP_TTL_MS) {
        TermuxBridgeProbe.collect(
            termuxUid = runCatching<Int?> { appContext.packageManager.getApplicationInfo("com.termux", 0).uid }
                .recoverCatching { if (it is android.content.pm.PackageManager.NameNotFoundException) null else throw it },
            helperReady = { privilegeObservation().helperRootReady },
            helperRun = { HelperClient.sendBytes(it)?.toString(Charsets.UTF_8) },
        )
    }

    val snapCache = Cached(SNAP_TTL_MS, nowMs) {
        val privilege = privilegeObservation()
        val management = managementProjection(privilege)
        val d = densityCache.getWithSupplier { density.observeSizing(privilege) }
        ManagementSnapshot(
            facts = management.facts,
            live = management.live,
            caps = management.capabilities,
            capabilityRows = management.capabilityRows,
            privilege = privilege,
            densityCur = d.current,
            densityBase = d.base,
            fontScale = d.fontScale,
            wifiChronic = management.wifiChronic,
            confirmedSelfUpdate = ConfirmedSelfInstaller.available(appContext),
            networkAdb = management.networkAdb,
        )
    }
    val diagCache = Cached(DIAG_TTL_MS, nowMs) {
        diagnosticReport(checkNotNull(snapCache.peek()) {
            "diagnostics require the management snapshot to be built first"
        }, { termuxBridgeCache.get() }) +
            (DiagReader.companionDbLine(companionServerCache.get())?.let { "$it\n" } ?: "")
    }

    /** Call after any write that changes probed state (config apply/import/restore, density, tame),
     *  so the next render doesn't show pre-write values for a TTL. */
    fun snapInvalidate() {
        snapCache.invalidate()
        diagCache.invalidate()
        densityCache.invalidate()
    }

    /** Empirical proximity mode can change without a config write. Drop the stale capability view so
     *  the next Configure/dashboard request reflects learned reporting eligibility immediately. */
    fun invalidateCapabilitySnapshot() {
        snapCache.invalidate()
        diagCache.invalidate()
    }

    /** Storage is sampled live by status/UI; only the bounded diagnostic dump can retain an old value. */
    fun invalidateStorageHealthDiagnostics() {
        diagCache.invalidate()
    }

    /** Last management-request privilege proof for passive safety work. Never starts a fresh probe. */
    fun lastPrivilegeObservation(): PrivilegedRouteObservation? = snapCache.peek()?.privilege

    /** Last-known snapshot with a background refresh when stale — never blocks once built, so the
     *  Configure endpoints (form values, schema capabilities, Display card) render instantly like
     *  the dashboard. Blocks only before the start-up pre-warm has ever completed. */
    fun snapStaleOk(): ManagementSnapshot {
        return snapCache.staleWhileRevalidate { refresh, releaseAdmission ->
            if (isStopping()) return@staleWhileRevalidate false
            val job = scope.launch(Dispatchers.IO) { runCatching { refresh() } }
            job.invokeOnCompletion { releaseAdmission() }
            !job.isCancelled
        }
    }

    /** Whether ADB is open without this app, from the last snapshot, under the ownership that holds now. When the
     *  ownership changed since that snapshot the opener is unknown: false, and a refresh starts now rather than
     *  after the snapshot's age runs out. */
    fun networkAdbExternal(persisted: Boolean, managed: Boolean): Boolean {
        val epoch = io.panelassistant.android.Config.networkAdbOwnershipEpoch.get()
        snapStaleOk().networkAdb.externalUnder(persisted, managed, epoch)?.let { return it }
        snapCache.invalidate()
        snapStaleOk()
        return false
    }

    /** Read again only where the answer can be shown: elsewhere each status poll would copy the Companion's
     *  database to storage for a warning no surface renders. */
    fun companionServersStaleOk(dashboardPackage: String): CompanionDb.ServerObservation {
        if (!CompanionDb.warningApplies(dashboardPackage)) {
            return companionServerCache.peek() ?: CompanionDb.ServerObservation.UNKNOWN
        }
        return companionServerCache.staleWhileRevalidate { refresh, releaseAdmission ->
            if (isStopping()) return@staleWhileRevalidate false
            val job = scope.launch(Dispatchers.IO) { runCatching { refresh() } }
            job.invokeOnCompletion { releaseAdmission() }
            !job.isCancelled
        }
    }

    /** Dashboard rendering never performs the cold root/SQLite read; startup prewarm owns that path. */
    fun companionServersForRender(dashboardPackage: String): CompanionDb.ServerObservation? =
        companionServerCache.peek()?.let { companionServersStaleOk(dashboardPackage) }

    private val diagAdmission = Any()
    private var diagRefresh: Job? = null

    /** Complete support report. Its own expensive probes run only in the single-flight refresh. A recent
     * report is answered at once; for an old or invalidated one the request waits for that refresh, up to
     * [diagWaitMs], then gets the last report, whose `[captured]` line says how old it is. */
    fun diagStaleOk(): String {
        // The documented cold path may block, but builds the facts snapshot first so the first complete
        // report is coherent. Once a report exists, both refreshes happen sequentially in the background.
        if (diagCache.peek() == null) {
            snapCache.get()
            return diagCache.get()
        }
        val tooOld = diagCache.ageMs() > DIAG_MAX_AGE_MS
        val (last, refreshing) = synchronized(diagAdmission) {
            diagCache.staleWhileRevalidate { refresh, releaseAdmission ->
                if (isStopping()) return@staleWhileRevalidate false
                val job = scope.launch(Dispatchers.IO) {
                    runCatching { snapCache.get() }
                    runCatching { refresh() }
                }
                diagRefresh = job
                job.invokeOnCompletion { releaseAdmission() }
                !job.isCancelled
            } to diagRefresh
        }
        if (!tooOld || refreshing == null) return last
        runBlocking { withTimeoutOrNull(diagWaitMs) { refreshing.join() } }
        return diagCache.peek() ?: last
    }

    fun prewarm(onCompanionUrl: (String) -> Unit) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        var managementSucceeded = false
        var companionSucceeded = false
        runPrewarmPhases(
            isStopping = isStopping,
            management = {
                managementSucceeded = runCatching { snapCache.get() }
                    .onFailure { Log.w(TAG, "management snapshot prewarm failed", it) }
                    .isSuccess
            },
            companion = {
                companionSucceeded = runCatching {
                    val observed = companionServerCache.get()
                    observed.preferredUrl?.let { onCompanionUrl(it) }
                }.onFailure { Log.w(TAG, "Companion server observation prewarm failed", it) }
                    .isSuccess
            },
        )
        if (managementSucceeded && companionSucceeded) {
            Log.i(TAG, "management prewarm completed in " +
                "${android.os.SystemClock.elapsedRealtime() - startedAt}ms")
        }
    }

    companion object {
        private const val TAG = "ha-paneld/http"
        // Probe-cache TTLs: the dashboard renders from the snapshot, so these bound both staleness
        // and how often the su round-trips can run. Density/su flap even less than the rest.
        const val SNAP_TTL_MS = 15_000L
        private const val DIAG_TTL_MS = 15_000L
        /** A report older than this is not given out while a new one can be built. */
        private const val DIAG_MAX_AGE_MS = 60_000L
        /** Below the five seconds after which Panel Assistant gives up reading the report. */
        private const val DIAG_WAIT_MS = 3_000L
        private const val DENSITY_TTL_MS = 30_000L
        private const val SU_TTL_MS = 60_000L
        private const val COMPANION_URL_TTL_MS = 60_000L
    }
}
