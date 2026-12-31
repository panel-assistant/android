package io.panelassistant.android

import android.app.Activity
import android.content.ContextWrapper
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.view.View
import android.webkit.ValueCallback
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.EntityLearningProtocol
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import java.lang.reflect.Proxy
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/**
 * A [DashboardActivity] on the plain JVM, for tests that drive its own renderer entry points (the
 * watchdog fire, the periodic check, a teardown) and observe what reaches the WebView, the cover and the
 * process-global renderer state.
 *
 * No Robolectric: the activity, its Handler and the cover's surface are allocated without constructors, and
 * only the collaborators those entry points use are filled in, from production classes. Framework calls
 * return mockable-jar defaults; Handler posts run only when a test opts into the virtual clock.
 */
internal class DashboardRendererRig(
    prefs: Map<String, Any?> = SIGNED_IN,
    /** Where the entity gate's hold screens run; a cancelled scope keeps them from painting a status screen. */
    entityGateScope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
    /** The activity's own scope; by default nothing launched on it ever runs. */
    activityScope: CoroutineScope = CoroutineScope(java.util.concurrent.Executor {}.asCoroutineDispatcher()),
    /** Let the entity gate show the setup-question screen, recording its actions and the settings it opens. */
    var setupQuestion: Boolean = false,
) : AutoCloseable {
    /** The setup-question screen's actions as last painted, and every settings path the gate opened. */
    var question: List<Pair<Int, () -> Unit>>? = null
    val opened = mutableListOf<String>()
    val activity: DashboardActivity = allocate(DashboardActivity::class.java)
    private val main: Handler = allocate(Handler::class.java)
    /** The activity's page, built by its own factory. */
    val page: DashboardPage = factory("createPage") as DashboardPage
    val gate: RendererGenerationGate get() = paged("generations") as RendererGenerationGate
    val owner = BuiltinDashboard.acquireActivityOwner()
    /** Clock ticks the status screens and the cover asked to have posted, in order. */
    val posted = mutableListOf<Runnable>()
    val reloadNotices = mutableListOf<String>()
    /** What the activity asked Home Assistant about its home dashboard, waiting for a test's answer. */
    val homeQuestions = java.util.concurrent.LinkedBlockingQueue<HomeQuestion>()
    /** Why a screen was put in place of the dashboard, by the home or the loader; the JVM has no text to paint one. */
    val blocked = mutableListOf<AdmissionOutcome>()
    /** The page a build puts up there and then, as on a panel whose filter Home Assistant does not manage. */
    var buildsAtOnce: DashboardSurface? = null

    /** The activity's build has its surface: [surface] is the page now, and opens on [path] or the navigation waiting. */
    fun built(surface: DashboardSurface, path: String) {
        web = surface
        loader.loadFirst(surface, config, path)
    }
    private val recordPost: (Runnable, Long) -> Unit = { tick, _ -> posted += tick }
    /** What the activity stands over its page, built by its own factory. */
    val pageCovers: DashboardCovers get() = get("covers") as DashboardCovers
    /** The notice covering a page with nothing of Home Assistant's to show. */
    val cover: DashboardWebCover get() = coverField("webCover").get(pageCovers) as DashboardWebCover
    val bridge = DashboardFrontendBridge(main, CoroutineScope(Job()), proxy(DashboardFrontendBridge.Host::class.java))
    /** The settings store behind [config], to read what a write left behind. */
    val store = fakePreferences(prefs)
    val config = Config(store.instance)
    private val entityGate = DashboardEntityGate(
        activity = allocate(AppCompatActivity::class.java),
        main = main,
        scope = entityGateScope,
        statusScreens = allocate(DashboardStatusScreens::class.java),
        page = page,
        host = object : DashboardEntityGate.Host {
            override val screenAwake get() = pacer.screenAwake
            override fun buildAndLoad(config: Config) = error("no rebuild expected")
            override fun teardownWeb() { if (!setupQuestion) error("no teardown expected") }
            override fun reconcile() = error("no reconcile expected")
        },
        readConfig = { config },
        openSettings = { opened += it },
        questionPainter = { actions -> if (setupQuestion) question = actions else error("no setup question expected") },
    )

    /** The activity's own lifecycle registry, resumed as on a panel showing the dashboard; tests move it. */
    val lifecycle: androidx.lifecycle.LifecycleRegistry = androidx.lifecycle.LifecycleRegistry.createUnsafe(activity)

    /** The children of the page's frame, bottom to top: as on a panel, the page is not the first of them. */
    private var children = mutableListOf<View>()

    /** What stands over the page, bottom to top above the WebView's own layout. */
    val covers: MutableList<View> get() = children.subList(children.indexOfFirst { it is EdgePullRefreshLayout } + 1, children.size)
    /** Requests to copy the dashboard on screen, answered when a test chooses. */
    val frameRequests = mutableListOf<(Bitmap?) -> Unit>()
    /** What each of those requests was given to copy: null where the page is not drawn in this window. */
    val copied = mutableListOf<View?>()
    val loadingScreensMade get() = loadingScreens.size
    /** What the loading screens were told, in order. */
    val loadingScreenHeard = mutableListOf<String>()
    private val loadingScreens = mutableListOf<DashboardCover>()
    /** Checks the activity put off until the page has had time to draw more. */
    val pageChecks = mutableListOf<() -> Unit>()

    /** Give the page the layouts its WebView normally sits in. */
    fun install() {
        val pull = allocate(EdgePullRefreshLayout::class.java)
        children = mutableListOf(View(ContextWrapper(null)), pull)
        page.root = pageRoot(children)
        page.pull = pull
    }

    private fun pageRoot(children: MutableList<View>) = object : FrameLayout(ContextWrapper(null)) {
        override fun addView(child: View, index: Int) { children.add(index, child) }
        override fun getChildAt(index: Int): View? = children.getOrNull(index)
        override fun getChildCount() = children.size
        override fun removeView(view: View) { children -= view }
    }

    /** Tear the WebView down and put [view] in a new root, as every rebuild of the renderer does. */
    fun rebuild(view: RecordingWebView) {
        call("teardownWeb")
        mount(view)
    }

    /** Put [view] in a new root once the WebView before it is gone. */
    fun mount(view: RecordingWebView) {
        val pull = allocate(EdgePullRefreshLayout::class.java)
        val next = mutableListOf(View(ContextWrapper(null)), pull)
        page.pull = pull
        pageCovers.carryTo(pageRoot(next))
        children = next
        generation = gate.open()
        show(view)
    }

    init {
        var type: Class<*>? = DashboardActivity::class.java
        while (type != null) {
            type.declaredFields.filter { androidx.lifecycle.LifecycleRegistry::class.java.isAssignableFrom(it.type) }
                .forEach { it.isAccessible = true; it.set(activity, lifecycle) }
            type = type.superclass
        }
        lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
        set("main", main)
        set("activityScope", activityScope)
        page.owner = owner
        set("page", page)
        setPaged("generation", gate.open())
        set("shownSettings", factory("createShownSettings"))
        set("bridge", bridge)
        set("activityConfig", config)
        set("entityGate", entityGate)
        set("viewerAdmission", { null })
        BuiltinDashboard.consumeNavPath()
        BuiltinDashboard.consumeReloadRequest()
        BuiltinDashboard.consumeReloadReason()
        // The activity's own factory, so the pacer reads this activity back exactly as it does on a panel.
        set("pacer", factory("createPacer"))
        set("admissionRetryPolicy", AdmissionRetryPolicy())
        // The activity's own status-screen factory, wired as on a panel but posting into [posted].
        set("statusScreens", factory("createStatusScreens"))
        val paintReload: (AppCompatActivity, android.view.View?, String) -> android.view.View = { _, _, reason ->
            reloadNotices += reason
            allocate(android.view.View::class.java)
        }
        DashboardStatusScreens::class.java.getDeclaredField("paintReloadCard").apply { isAccessible = true }
            .set(statusScreens, paintReload)
        val ask: AskForHomeDashboard = { path, stillCurrent, forceLive ->
            HomeQuestion(path, stillCurrent, forceLive).also { homeQuestions.put(it) }.answer.await()
        }
        set("covers", factory("createCovers"))
        val copyFrame: (Activity, View?, (Bitmap?) -> Unit) -> Unit = { _, view, done -> copied += view; frameRequests += done }
        val newLoadingScreen: (AppCompatActivity, Config) -> DashboardCover = { _, _ ->
            object : DashboardCover(ContextWrapper(null)) {
                override fun opening(awake: Boolean) { super.opening(awake); loadingScreenHeard += if (awake) "opening" else "opening dark" }
                override fun screenChanged(awake: Boolean) { loadingScreenHeard += if (awake) "lit" else "dark" }
                override fun connected() { loadingScreenHeard += "connected" }
            }.also { loadingScreens += it }
        }
        val later: (() -> Unit, Long) -> Unit = { action, _ -> pageChecks += action }
        setCover("copyFrame", copyFrame)
        setCover("later", later)
        setCover("newLoadingScreen", newLoadingScreen)
        // The activity's own factory, asking the test instead of Home Assistant.
        set("home", factory("createHome"))
        setHome("ask", ask)
        val host = homeField("host").get(homeChoice) as DashboardHome.Host
        setHome("host", object : DashboardHome.Host by host {
            override fun block(title: Int, detail: Int, outcome: AdmissionOutcome) { blocked += outcome }
            override fun build(config: Config, path: String) {
                built(buildsAtOnce ?: return host.build(config, path), path)
            }
        })
        set("loader", factory("createLoader"))
        val loaderHost = DashboardLoader::class.java.getDeclaredField("host").apply { isAccessible = true }
        val activityHost = loaderHost.get(loader) as DashboardLoader.Host
        loaderHost.set(loader, object : DashboardLoader.Host by activityHost {
            override fun block(title: Int, detail: Int, outcome: AdmissionOutcome) { blocked += outcome }
        })
        set("compatibilityAttempts", DashboardV2AttemptGate())
    }

    /** What the activity's own factory [name] builds; one that takes a clock posts into [posted]. */
    private fun factory(name: String): Any? =
        DashboardActivity::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
            .run { if (parameterCount == 0) invoke(activity) else invoke(activity, recordPost) }

    /** The activity's own page capture, over an audio manager that reports no recordings. */
    fun givePageCapture() = set(
        "pageCaptureOwner",
        DashboardActivity::class.java.getDeclaredMethod("createPageCapture", android.media.AudioManager::class.java)
            .apply { isAccessible = true }.invoke(activity, android.media.ScriptedAudioManager()),
    )

    /** The activity's status screens, as its own factory built them. */
    val statusScreens: DashboardStatusScreens get() = get("statusScreens") as DashboardStatusScreens

    /** The refused-login page offers no phone sign-in address, which it would read from the panel's own network. */
    fun withoutPhoneSignIn() {
        DashboardStatusScreens::class.java.getDeclaredField("signInAddress").apply { isAccessible = true }
            .set(statusScreens, { _: String -> null })
    }

    /** Make [view] the activity's WebView, its listeners already installed (as after its first load). */
    fun show(view: DashboardSurface, committed: String? = view.getUrl()) {
        web = view
        DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView").apply { isAccessible = true }.set(bridge, view)
        committed?.let { shownPage.onCommitVisible(it) }
    }

    /** The state after admission loaded [home]: compatibility checked for this address, the home dashboard
     *  resolved for this credential and path, and the entity filter and theme baked as configured. */
    fun admitted(home: String = "lovelace") = runBlocking {
        set("compatibilityReadyUrl", HA)
        homeResolved(home)
        set("dashboardThemeSignature", config.dashboardThemeEffective)
        entityGate.configureEntityFilter(config, entityGate.prepareEntityFilter(config))
    }

    /** The home dashboard as resolved live for the credential and path configured now. */
    fun homeResolved(
        home: String,
        source: EntityLearningProtocol.HomeDashboardSource = EntityLearningProtocol.HomeDashboardSource.EXPLICIT,
    ) = setHome("resolution", OwnedHomeDashboardResolution(
        HomeDashboardResolutionOwner(config.haAuthSnapshot().stableOwner(), config.homeDashboard.trim()),
        EntityLearningProtocol.HomeDashboardResolution(home, source),
    ))

    /** Deliver a relaunch to the renderer's own intent handling, as `onNewIntent` does, and wait for it. */
    fun relaunch(intent: Intent?) = runBlocking { suspendCall("handleNewIntent", intent) }

    private suspend fun suspendCall(name: String, vararg args: Any?): Any? {
        val method = DashboardActivity::class.java.declaredMethods.single { it.name == name }.apply { isAccessible = true }
        return suspendCoroutineUninterceptedOrReturn { continuation -> method.invoke(activity, *args, continuation) }
    }

    /** Stand the reconnecting or latch cover over the page, as a failed load or a refused login leaves it. */
    fun coverShown() {
        DashboardWebCover::class.java.getDeclaredField("cover").apply { isAccessible = true }
            .set(cover, allocate(StatusSurface::class.java))
    }

    val coverUp: Boolean get() = DashboardWebCover::class.java.getDeclaredField("cover").apply { isAccessible = true }.get(cover) != null

    // Where the activity keeps its page and its home dashboard. Tests use these, so only this file changes
    // when that state moves.
    var phase: RendererPhase
        get() = page.phase
        set(value) = setPaged("phase", value)
    var web: DashboardSurface?
        get() = page.surface
        set(value) { page.surface = value }
    var generation: Long
        get() = page.generation
        set(value) = setPaged("generation", value)
    var route: HaConnectionRoute?
        get() = page.route
        set(value) { page.route = value }
    val shownPage: ShownPageTracker get() = page.shown

    /** The address the on-panel sign-in is showing for. */
    var signInUrl: String?
        get() = page.signInUrl
        set(value) { page.signInUrl = value }

    /** Counts the navigations that chose where the page goes. */
    val navigations: Long get() = homeField("navigationEpoch").get(homeChoice) as Long

    /** Whom the home dashboard is being looked up for now. */
    val homeCheckingFor: HomeDashboardResolutionOwner? get() = homeField("checkingOwner").get(homeChoice) as HomeDashboardResolutionOwner?

    class HomeQuestion(val path: String, val stillCurrent: () -> Boolean, val forceLive: Boolean) {
        val answer = kotlinx.coroutines.CompletableDeferred<EntityLearningProtocol.HomeDashboardResolution?>()
    }

    /** The dashboard route the app last sent the page to. */
    fun aimedAt(path: String) = homeChoice.sentTo(path)

    /** Where "home" goes now, or null while it is not known. */
    val home: String? get() = homeChoice.path(config)

    /** The idle check that runs once a minute. */
    fun idleCheck() {
        DashboardHome::class.java.getDeclaredMethod("onIdleCheck").apply { isAccessible = true }.invoke(homeChoice)
    }

    /** The activity's choice of home dashboard, built by its own factory. */
    val homeChoice: DashboardHome get() = get("home") as DashboardHome
    private fun homeField(name: String) = DashboardHome::class.java.getDeclaredField(name).apply { isAccessible = true }
    private fun coverField(name: String) = DashboardCovers::class.java.getDeclaredField(name).apply { isAccessible = true }

    /** Since when the outage on screen counts, or 0 while there is none. */
    val outageSince: Long get() = coverField("reconnectingSinceMs").get(pageCovers) as Long

    /** Replace part of the activity's covers: what draws them, or what their clock reads. */
    fun setCover(name: String, value: Any?) = coverField(name).set(pageCovers, value)
    private fun setHome(name: String, value: Any?) = homeField(name).set(homeChoice, value)

    /** The dashboard a renderer being built will open on, while the build waits for its filter. */
    val buildingAt: String? get() = get("rendererCreateHomePath") as String?
    val buildJob: Job? get() = get("rendererCreateJob") as Job?

    /** Start again with no page, home not looked up, on a panel whose filter Home Assistant manages: a build then waits
     *  for the filter, so a test sees where it will open without a WebView the JVM cannot make. */
    fun launchesWithNoPage() {
        web = null
        homeChoice.invalidate()
        filterServedFor("")
        homeChoice.resolve(config)
    }

    /** Home Assistant manages the entity filter, and the one it last gave is for [dashboard]. */
    fun filterServedFor(dashboard: String) = config.edit {
        for (key in listOf("dashboard_entity_instance", SERVED_FILTER_INSTANCE_KEY)) putString(key, "instance")
        for (key in listOf("dashboard_entity_instance_origin", SERVED_FILTER_ORIGIN_KEY)) putString(key, HA)
        putString("dashboard_entity_dashboard_path", dashboard)
        putString(SERVED_FILTER_AUTHORITY_KEY, "server")
    }

    /** The loading screen a launch puts up is still on, so nothing else is said while home is looked up. */
    fun launchScreenUp() { page.root = allocate(DashboardLoadingScreen::class.java) }

    /** Give the page a live bus session and return what is sent over it. A full load cannot run on one: the new
     *  document's bus rotation needs resources. */
    fun liveBus(): List<String> {
        val scripts = mutableListOf<String>()
        val busView = object : SystemDashboardSurface(ContextWrapper(null)) {
            override fun evaluateJavascript(script: String, resultCallback: android.webkit.ValueCallback<String>?) {
                scripts += script
            }
        }
        val host = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(DashboardFrontendBridge.Host::class.java)) { _, method, _ ->
            when (method.name) {
                "rendererCurrent", "routeCurrent" -> true
                "currentWeb" -> busView
                else -> if (method.returnType == Boolean::class.javaPrimitiveType) false else null
            }
        } as DashboardFrontendBridge.Host
        val live = DashboardFrontendBridge(main, CoroutineScope(Job()), host)
        fun field(name: String) = DashboardFrontendBridge::class.java.getDeclaredField(name).apply { isAccessible = true }
        val bus = field("externalBus").get(live) as ExternalBusController
        field("session").set(live, bus.beginDocument(rendererGeneration = 1L, kioskEnabled = false))
        use(live)
        return scripts
    }

    /** The page now loading reports that it has connected, over the bus session it was given. */
    fun connected() = pageSays(ExternalBusProtocol.ConnectionEvent.CONNECTED)

    fun pageSays(event: ExternalBusProtocol.ConnectionEvent) {
        val session = DashboardFrontendBridge::class.java.getDeclaredField("session").apply { isAccessible = true }.get(bridge)
        loader.onConnectionStatus(event, generation, checkNotNull(session as ExternalBusController.Session?) { "no page is loading" })
    }

    /** Put [bridge] in place of the activity's, wherever it is held. */
    fun use(bridge: DashboardFrontendBridge) {
        set("bridge", bridge)
        setHome("bridge", bridge)
        setCover("bridge", bridge)
        DashboardLoader::class.java.getDeclaredField("bridge").apply { isAccessible = true }.set(loader, bridge)
    }

    /** How the page loads and recovers, built by the activity's own factory. */
    val loader: DashboardLoader get() = get("loader") as DashboardLoader

    /** Home Assistant refuses the login for good, as the token refresher reports it. */
    fun refuseLogin() {
        repeat(2) { loader.onAuthRejected(generation) }
        check(page.authLatched) { "the login was not refused" }
    }

    /** The panel was last touched [minutes] ago; the JVM's clock reads 0. */
    fun untouchedFor(minutes: Int) = setHome("lastTouchAt", -minutes * 60_000L)

    /** The client the activity installs on a WebView it built for [generation]: its compiled class has no fixed name. */
    fun webViewClient(view: DashboardSurface? = web, generation: Long = this.generation): WebViewClient {
        val type = (1..9).mapNotNull {
            runCatching { Class.forName("io.panelassistant.android.DashboardActivity\$createWebView\$$it\$1") }.getOrNull()
        }.single { WebViewClient::class.java.isAssignableFrom(it) }
        val constructor = type.declaredConstructors.single().apply { isAccessible = true }
        return constructor.newInstance(*constructor.parameterTypes.map {
            when (it) {
                DashboardActivity::class.java -> activity
                java.lang.Long.TYPE -> generation
                Config::class.java -> config
                SystemDashboardSurface::class.java -> view
                else -> error("Unexpected client constructor parameter $it")
            }
        }.toTypedArray()) as WebViewClient
    }

    /** What the activity gives a bundled engine to report to, for a surface built for the current generation. */
    fun engineEvents(): DashboardSurfaceEvents = DashboardActivity::class.java
        .getDeclaredMethod("surfaceEvents", Config::class.java, java.lang.Long.TYPE)
        .apply { isAccessible = true }.invoke(activity, config, generation) as DashboardSurfaceEvents

    fun call(name: String, vararg args: Any?) {
        DashboardActivity::class.java.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(activity, *args)
    }

    /** The activity's renderer pacer: its watchdog, dark settle, screen fan-out and memory ceiling. */
    val pacer: DashboardRendererPacer get() = get("pacer") as DashboardRendererPacer

    /** Call one of the pacer's own entry points, as the activity's Handler, screen listener or loads do. */
    fun pace(name: String, vararg args: Any?) {
        DashboardRendererPacer::class.java.declaredMethods.single { it.name == name && it.parameterCount == args.size }
            .apply { isAccessible = true }.invoke(pacer, *args)
    }

    fun setPaced(name: String, value: Any?) {
        DashboardRendererPacer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(pacer, value)
    }

    private fun paged(name: String): Any? =
        DashboardPage::class.java.getDeclaredField(name).apply { isAccessible = true }.get(page)

    private fun setPaged(name: String, value: Any?) =
        DashboardPage::class.java.getDeclaredField(name).apply { isAccessible = true }.set(page, value)

    fun set(name: String, value: Any?) {
        DashboardActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.set(activity, value)
    }

    fun get(name: String): Any? =
        DashboardActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity)

    override fun close() = BuiltinDashboard.releaseActivityOwner(owner)

    companion object {
        const val HA = "http://ha.local:8123"
        val SIGNED_IN: Map<String, Any?> = mapOf("panel_id" to "renderer_fixture", "ha_url" to HA, "ha_token" to "token")

        @Suppress("UNCHECKED_CAST")
        fun <T> allocate(type: Class<T>): T {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
            return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(field.get(null), type) as T
        }

        @Suppress("UNCHECKED_CAST")
        // The renderer and its route are current; the other host members answer nothing.
        private fun <T> proxy(type: Class<T>): T = Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, _ ->
            when (method.returnType) {
                java.lang.Boolean.TYPE -> true
                else -> null
            }
        } as T
    }
}

/** A WebView that records what the renderer asks of it. */
internal open class RecordingWebView(
    private val pageUrl: String?,
    /** Answer each script at once, as a live page's JavaScript thread does, so work queued behind it runs. */
    private val answerScripts: Boolean = false,
    /** What an answered script reports back. */
    private val scriptAnswer: String? = null,
    /** The same, for a test that changes it as it goes. */
    private val answer: () -> String? = { scriptAnswer },
) : SystemDashboardSurface(ContextWrapper(null)) {
    val calls = mutableListOf<String>()
    override fun getUrl(): String? = pageUrl
    override fun loadUrl(url: String) { calls += "loadUrl $url" }
    override fun reload() { calls += "reload" }
    override fun setInitialScale(scaleInPercent: Int) { calls += "setInitialScale $scaleInPercent" }
    override fun onPause() { calls += "onPause" }
    override fun onResume() { calls += "onResume" }
    override fun pauseTimers() { calls += "pauseTimers" }
    override fun resumeTimers() { calls += "resumeTimers" }
    override fun destroy() { calls += "destroy" }
    override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) {
        // Counting the cards on screen, for the picture held over a reload, changes nothing on the page.
        calls += when {
            script == DarkPageScript.HIDE -> "told hidden"
            script == DarkPageScript.SHOW -> "told shown"
            "ha-card" in script -> "countCards"
            else -> "evaluateJavascript"
        }
        if (answerScripts) resultCallback?.onReceiveValue(answer())
    }
    override fun postVisualStateCallback(requestId: Long, callback: VisualStateCallback) { calls += "uncover" }
    override fun loadDataWithBaseURL(baseUrl: String?, data: String, mimeType: String?, encoding: String?, historyUrl: String?) {
        calls += "loadData"
    }
}

/** A page held by [owner] for a part of the activity tested without it; nothing hears its phase. */
internal fun heldPage(owner: Long = 0L) = DashboardPage { _, _ -> }.also { it.owner = owner }
