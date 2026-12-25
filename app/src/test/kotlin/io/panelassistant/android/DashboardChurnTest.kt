package io.panelassistant.android

import android.content.ContextWrapper
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.SystemClock
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.panelassistant.android.control.BuiltinDashboard
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboard.EntityFilterTelemetry
import io.panelassistant.android.dashboard.EntityLearningManager
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardResolution
import io.panelassistant.android.dashboard.EntityLearningProtocol.HomeDashboardSource
import io.panelassistant.android.dashboard.EntityLearningRuntime
import io.panelassistant.android.dashboard.EntityObserverDocumentBridge
import io.panelassistant.android.dashboard.EntityTelemetryTarget
import io.panelassistant.android.dashboard.RendererEntityHold
import io.panelassistant.android.dashboard.UnknownEntityReadLookup
import io.panelassistant.android.dashboard.UnknownEntityReadRefresh
import io.panelassistant.android.dashboard.fetchHaCatalogStates
import io.panelassistant.android.panelassistant.PanelAssistantFilterLoadOwner
import io.panelassistant.android.panelassistant.PanelAssistantFilterObserverPort
import io.panelassistant.android.panelassistant.PanelAssistantFilterReporter
import io.panelassistant.android.panelassistant.PanelNotification
import java.io.File
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.PriorityQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The dashboard's months: pages loaded, reloaded, failed, crashed and rebuilt thousands of times. Nothing the
 * app keeps for a page may outlive it. What the web viewer itself keeps is not visible here.
 */
class DashboardChurnTest {
    @Before fun clock() {
        SystemClock.beginSensorTest()
        Uri.beginAddressTest()
    }

    @After fun release() {
        SystemClock.endSensorTest()
        Uri.endAddressTest()
        BuiltinDashboard.consumeNavPath()
        BuiltinDashboard.clearRendererLatch()
        RendererAdmissionRuntime.reset()
        RendererEntityHold.ended()
        HaCredentialManager.forgetRefusal()
    }

    /** One WebView reloaded for ever: nothing here ever tears it down, so nothing hides behind a teardown. */
    @Test fun reloadsKeepNothingOfTheDocumentsTheyReplace() = Bridge().use { b ->
        b.create()
        Churn.assertFlat(1_000, *b.gauges()) { i ->
            b.use(i)
            if (i % 7 == 6) b.bridge.suspend(b.view) // the load failed: a local notice stands there until the retry
            b.reload()
            b.steps.settle(b.scope)
        }
    }

    /** One page left open for months: what it asks for ends by an answer or by its own time limit. */
    @Test fun aPageThatIsNeverReloadedKeepsNothingOfItsRequests() = Bridge().use { b ->
        b.create()
        Churn.assertFlat(1_000, *b.gauges()) { i ->
            b.use(i)
            b.sent?.cancel() // whoever sent the notification has stopped waiting
            SystemClock.advanceSensorTest(6_000)
            b.steps.settle(b.scope)
            b.view.scripts.clear()
        }
    }

    /** The WebView itself replaced: torn down, crashed, or never finished being created. */
    @Test fun rebuildsKeepNothingOfTheViewsTheyReplace() = Bridge().use { b ->
        b.create()
        Churn.assertFlat(1_000, *b.gauges()) { i ->
            b.use(i)
            when (i % 3) {
                0 -> b.bridge.teardown()
                1 -> b.bridge.invalidateForCrash()
                else -> { b.bridge.teardown(); b.bridge.retireView(b.view); b.newView(); b.create(); b.bridge.abandonCreate() }
            }
            b.bridge.retireView(b.view)
            b.newView()
            b.create()
            b.steps.settle(b.scope)
        }
    }

    /** The activity's own page: connected, dropped, failed, crashed, sent to another home, and refused its login. */
    @Test fun theActivityKeepsNothingOfThePagesItRecoversFrom() {
        val steps = Steps()
        val scope = CoroutineScope(Job() + steps)
        val rig = DashboardRendererRig(activityScope = scope, setupQuestion = true) // a rebuild stops at the setup question
        val dead = Dead()
        var page = Page("$HA/lovelace/0")
        fun connect() {
            val engine = rig.engineEvents()
            engine.pageStarted(page, page.address)
            engine.pageShown(page, page.address)
            rig.connected()
        }
        fun remount() {
            dead += page
            page = Page("$HA/lovelace/0")
            rig.mount(page)
            rig.pace("reload", "test")
        }
        rig.install()
        rig.show(page)
        rig.setCover("dark", { true })
        rig.withoutPhoneSignIn()
        rig.admitted("/lovelace")
        rig.set("builtAuthOwner", rig.config.haAuthSnapshot().stableOwner())
        rig.pace("reload", "test")
        connect()
        try {
            Churn.assertFlat(
                600,
                posted(),
                Churn.Gauge("lifecycle observers") { rig.lifecycle.observerCount.toLong() },
                Churn.Gauge("activity jobs") { scope.children() },
                Churn.Gauge("covers") { rig.covers.size.toLong() },
                Churn.Gauge("remembered places") { (field(rig.homeChoice, "places") as Collection<*>).size.toLong() },
                dead.gauge(),
            ) { i ->
                when (i % 6) {
                    0 -> rig.pace("reload", "test")
                    1 -> { // the page drops its connection and is not back before the watchdog acts
                        rig.loader.onConnectionStatus(ExternalBusProtocol.ConnectionEvent.DISCONNECTED, rig.generation, rig.session())
                        SystemClock.advanceSensorTest(40_000)
                    }
                    2 -> { // the load fails, and the watchdog tries again
                        rig.pace("reload", "test")
                        rig.engineEvents().pageStarted(page, page.address)
                        rig.engineEvents().loadFailed(page, "connection refused")
                        SystemClock.advanceSensorTest(40_000)
                    }
                    3 -> { // the renderer dies under the page, sometimes with another app in front
                        val hidden = i % 4 == 3
                        if (hidden) rig.lifecycle.handleLifecycleEvent(androidx.lifecycle.Lifecycle.Event.ON_STOP)
                        rig.webViewClient().onRenderProcessGone(page, Gone)
                        BuiltinDashboard.clearRendererLatch()
                        if (hidden) rig.lifecycle.currentState = androidx.lifecycle.Lifecycle.State.RESUMED
                        remount()
                    }
                    4 -> { // another home dashboard is chosen, and Home Assistant answers behind the page
                        rig.config.setHomeDashboard(if (rig.config.homeDashboard == "/garden") "/lovelace" else "/garden")
                        rig.relaunch(null)
                        steps.until("Home Assistant is asked") { rig.homeQuestions.isNotEmpty() }
                        val answer = if (i % 4 == 0) null else HomeDashboardResolution(rig.config.homeDashboard, HomeDashboardSource.EXPLICIT)
                        rig.homeQuestions.remove().answer.complete(answer)
                        steps.until("the answer is taken") { rig.homeCheckingFor == null }
                        SystemClock.advanceSensorTest(60_000)
                    }
                    else -> { // the login is refused for good, then someone asks to try again
                        rig.refuseLogin()
                        SystemClock.advanceSensorTest(60_000)
                        rig.loader.consentToRetry("test")
                        rig.pace("reload", "test")
                    }
                }
                if (rig.web == null) remount() // the watchdog gave the page up
                connect()
                SystemClock.advanceSensorTest(30_000)
                if (rig.homeCheckingFor != null) {
                    steps.until("Home Assistant is asked") { rig.homeQuestions.isNotEmpty() }
                    rig.homeQuestions.remove().answer.complete(
                        HomeDashboardResolution(rig.config.homeDashboard.ifBlank { "/lovelace" }, HomeDashboardSource.EXPLICIT))
                }
                steps.settle(scope)
                page.scripts.clear()
                page.calls.clear()
                listOf(rig.posted, rig.reloadNotices, rig.blocked, rig.frameRequests, rig.copied, rig.pageChecks,
                    rig.loadingScreenHeard, rig.opened, field(rig, "loadingScreens") as MutableList<*>).forEach { it.clear() }
            }
        } finally {
            scope.cancel()
            rig.close()
        }
    }

    /** The screen that holds the dashboard back until its entity list is known, held and released for ever. */
    @Test fun entityHoldsLeaveNoTimerOrJobBehind() {
        val store = fakePreferences(mapOf(
            "ha_url" to HA, "home_dashboard" to "lovelace", "dashboard_entity_learning" to true,
        ))
        val fresh = store.values.toMap()
        val config = Config(store.instance)
        val dead = Dead()
        var rig = EntityHoldRig(config)
        fun timers() = field(rig, "pending") as Collection<*>
        val gauges = arrayOf(
            Churn.Gauge("hold timers") { timers().size.toLong() },
            Churn.Gauge("hold jobs") { (field(rig, "work") as Job).children.count().toLong() },
            posted(), dead.gauge(),
        )
        fun cycle(i: Int) {
            RendererEntityHold.ended()
            store.values.clear()
            store.values += fresh
            rig.screenAwake = i % 5 != 4
            rig.start()
            rig.advance(if (i % 3 == 0) 20_000L else RendererEntityHold.BOUND_MS + 1_000L) // answered early, or released
            if (i % 2 == 0) check(config.commitDashboardEntitySubscription(true, listOf("light.office"), applied = true))
            rig.advance(30_000L)
            listOf(rig.shown, rig.admitted, rig.retries, rig.probes, rig.opened).forEach { it.clear() }
        }
        try {
            Churn.assertFlat(150, *gauges) { cycle(it) }
            // The same again with the activity itself replaced each time.
            Churn.assertFlat(150, *gauges) { i ->
                dead += rig.gate
                val now = rig.now
                rig.close()
                rig = EntityHoldRig(config, startAt = now)
                cycle(i)
            }
        } finally {
            rig.close()
        }
    }

    /** Cards naming entities the panel does not know, which appear, go away, or never existed. */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun entitiesThatComeAndGoAreForgotten() {
        val scope = TestScope()
        val lock = Any()
        var target = EntityTelemetryTarget(1L, "home", "/lovelace")
        var launches = 0L
        val policy = UnknownEntityReadRefresh(recheckMs = 3_600_000L, spacingMs = 300_000L, debounceMs = 5_000L, capacity = 100)
        val lookup = UnknownEntityReadLookup(
            policy, scope.backgroundScope, lock, clock = { scope.testScheduler.currentTime },
            current = { it == target }, launches = { launches }, startSync = { launches++ },
        )
        fun size(name: String) = (field(policy, name) as Collection<*>).size.toLong()
        val gauges = arrayOf(
            Churn.Gauge("ids looked for") { (field(policy, "lookedFor") as Map<*, *>).size.toLong() },
            Churn.Gauge("ids waiting") { size("waiting") },
            Churn.Gauge("reads to replay") { size("replays") },
            Churn.Gauge("lookup jobs") { scope.backgroundScope.children() },
        )
        fun cycle(i: Int, moved: Boolean) {
            lookup.onUnknownReads((0 until 10).mapTo(HashSet()) { "sensor.new_${i}_$it" }, target)
            if (moved) { // another dashboard while the lookup waits
                target = EntityTelemetryTarget(target.generation + 1, "home", "/page-$i")
                lookup.onUnknownReads(setOf("sensor.once_$i"), target)
            }
            scope.testScheduler.advanceTimeBy(600_000L)
            scope.testScheduler.runCurrent()
            if (i % 5 != 0) lookup.replayAfter(launches, target) { _, _ -> } // else the sync failed
        }
        Churn.assertFlat(1_000, *gauges) { cycle(it, moved = false) }
        Churn.assertFlat(1_000, *gauges) { cycle(it, moved = it % 2 == 0) }
    }

    /** The keeper of the entity list, given new lists for months and replaced with the service that owns it. */
    @Test fun entityListsAndTheirKeepersAreReplacedWhole() {
        // The JVM has no database, so saving a batch may fail; only what is left behind counts here.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, _ -> })
        val store = fakePreferences(mapOf(
            "panel_id" to "churn", "ha_url" to HA, "home_dashboard" to "/lovelace", "dashboard_entity_learning" to true,
        ))
        val config = Config(store.instance)
        checkNotNull(config.prepareDashboardEntityInstance(HA, "/lovelace", "ha-churn"))
        check(config.commitDashboardEntitySubscription(true, listOf("light.a"), applied = true))
        val place = object : ContextWrapper(null) {
            override fun getFilesDir() = File("build")
            override fun getNoBackupFilesDir() = File("build")
            override fun getDatabasePath(name: String) = File("build", name)
            override fun getApplicationContext() = this
        }
        val dead = Dead()
        var told = 0
        fun keeper() = EntityLearningManager(place, config, scope, onFilterChanged = { told++ })
            .also { EntityLearningRuntime.attach(it) }
        var keeper = keeper()
        val settings = store.values.size.toLong()
        try {
            Churn.assertFlat(
                500, Churn.Gauge("keeper jobs", allowance = 1) { scope.children() }, Churn.threads(),
                Churn.Gauge("stored settings", allowance = 4) { store.values.size - settings }, dead.gauge(),
            ) { i ->
                val ids = listOf("light.a", "sensor.n${i % 7}").sorted()
                keeper.applyServedFilter("ha-churn", ids, if (i % 9 == 8) "wrong" else EntityFilterProtocol.hash(ids))
                EntityLearningRuntime.recordAccessBatch("""{"accessed":{"light.a":1},"missing":["sensor.gone_$i"]}""")
                if (i % 4 == 3) { // the service restarts with the last batch still waiting to be saved
                    EntityLearningRuntime.detach(keeper)
                    keeper.close()
                    dead += keeper
                    keeper = keeper()
                    keeper.start() // the list is served by now, so this opens no database
                }
            }
            assertTrue("new lists were taken", told > 0)
        } finally {
            EntityLearningRuntime.detach(keeper)
            keeper.close()
            scope.cancel()
        }
    }

    /** Access tokens renewed for months, by an instance that also refuses, fails and loses the race with a new login. */
    @Test fun tokenRefreshesLeaveNoRequestOpen() = LoopbackHa().use { ha ->
        val store = fakePreferences(mapOf("ha_url" to ha.url, "ha_token" to "old", "ha_client_id" to "${ha.url}/"))
        val config = Config(store.instance)
        Churn.assertFlat(
            100,
            Churn.Gauge("refreshes in flight") { (field(HaCredentialManager, "inFlight") as Map<*, *>).size.toLong() },
            Churn.threads(), Churn.openFiles(),
        ) { i ->
            store.values["ha_refresh_token"] = "login-$i" // each a new login, so nothing may be kept for the old one
            store.values["ha_token_expiry"] = 1L
            ha.reset()
            when (i % 10) {
                1 -> ha.answer(400, """{"error":"invalid_grant"}""")
                2 -> ha.answer(503, "{}")
                3 -> ha.answer(200, "not json")
                else -> ha.answer(200, """{"access_token":"fresh","expires_in":1800,"token_type":"Bearer"}""")
            }
            if (i % 10 == 4) { // the panel signs in again while the old login is still being asked about
                ha.hold()
                val asking = thread { HaCredentialManager.resolve(config, force = true) }
                ha.awaitRequests(1)
                store.values["ha_refresh_token"] = "login-$i-again"
                ha.answer(200, """{"access_token":"late","expires_in":1800}""")
                asking.join()
            } else {
                var asked = 0
                val result = HaCredentialManager.resolve(config, force = true, stillCurrent = { i % 10 != 5 || asked++ < 2 })
                if (i % 10 == 0) assertEquals("fresh", result.session?.accessToken)
            }
        }
    }

    /** The entity list read over HTTP and then the socket, answered, refused, cut off and abandoned half-way. */
    @Test fun entityScansCloseEveryConnection() {
        var status = HttpStatusCode.OK
        var cut = false
        var reached = CompletableDeferred<Unit>()
        var silent = false
        val instance = "c".repeat(32)
        val server = embeddedServer(CIO, port = 0, host = "127.0.0.1") {
            install(WebSockets)
            routing {
                get("/api/panel_assistant/instance") { call.respondText("""{"instance_id":"$instance"}""") }
                get("/api/states") { call.respondText("""[{"entity_id":"light.kitchen","state":"on","attributes":{}}]""", status = status) }
                webSocket("/api/websocket") {
                    send(Frame.Text("""{"type":"auth_required"}"""))
                    incoming.receive()
                    if (cut) return@webSocket
                    send(Frame.Text("""{"type":"auth_ok"}"""))
                    for (frame in incoming) {
                        reached.complete(Unit)
                        if (silent) continue
                        val id = JSONObject((frame as Frame.Text).readText()).getInt("id")
                        send(Frame.Text("""{"id":$id,"type":"result","success":false,"error":{"code":"unknown_error","message":"no"}}"""))
                    }
                }
            }
        }.start(wait = false)
        try {
            val url = "http://127.0.0.1:${runBlocking { server.engine.resolvedConnectors().single().port }}"
            val config = Config(fakePreferences(mapOf("panel_id" to "churn", "ha_url" to url, "ha_token" to "token")).instance)
            check(HaConnectionRoutes.learn(config, HaConnectionRoutes.current(config),
                HaConnectionAdvertisement(instance, "d".repeat(32), emptyList()), "entry"))
            val route = HaConnectionRoutes.current(config)
            Churn.assertFlat(100, Churn.threads(allowance = 8), Churn.openFiles(allowance = 12)) { i ->
                status = if (i % 4 == 0) HttpStatusCode.OK else HttpStatusCode.InternalServerError
                cut = i % 4 == 2
                silent = i % 4 == 3
                reached = CompletableDeferred()
                runBlocking {
                    val scan = async(Dispatchers.IO) { runCatching { fetchHaCatalogStates(config, route.url, "token", route) } }
                    if (silent) { reached.await(); scan.cancelAndJoin() } else assertEquals(i % 4 == 0, scan.await().isSuccess)
                }
            }
        } finally {
            server.stop(0, 500)
        }
    }

    private object Gone : RenderProcessGoneDetail() {
        override fun didCrash() = true
        override fun rendererPriorityAtExit() = 0
    }

    /** A page that remembers the scripts it was asked to run, and answers none until told to. */
    private class Page(val address: String) : RecordingWebView(address) {
        val scripts = mutableListOf<Pair<String, ValueCallback<String>?>>()
        override fun evaluateJavascript(script: String, resultCallback: ValueCallback<String>?) { scripts += script to resultCallback }
        fun ids(command: String) = scripts.filter { command in it.first }
            .mapNotNull { ID.find(it.first)?.groupValues?.get(1)?.toInt() }
    }

    /** Coroutines run only when the test says so; work finishing on another thread queues here too. */
    private class Steps : CoroutineDispatcher() {
        private val queue = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) = queue.put(block)
        fun drain(most: Int = Int.MAX_VALUE) { repeat(most) { (queue.poll() ?: return).run() } }
        fun until(what: String, done: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!done()) {
                assertTrue("never happened: $what", System.nanoTime() < deadline)
                queue.poll(1, TimeUnit.MILLISECONDS)?.run()
                SystemClock.advanceSensorTest(0) // what the work posted to the main thread
            }
        }
        fun settle(scope: CoroutineScope) = until("the page's work ends") { scope.children() == 0L }
    }

    /** What should be gone; the gauge collects first, so anything still counted is still held by something. */
    private class Dead {
        private val refs = mutableListOf<WeakReference<Any>>()
        operator fun plusAssign(gone: Any) { refs += WeakReference(gone) }
        fun gauge() = Churn.Gauge("dead pages still held", allowance = 2) {
            repeat(3) { System.gc(); refs.removeAll { it.get() == null }; if (refs.size > 2) Thread.sleep(5) }
            refs.size.toLong()
        }
    }

    /** The production bridge, with only the web viewer's registrations recorded, as in the listener lifetime test. */
    private class Bridge : AutoCloseable {
        val steps = Steps()
        val scope = CoroutineScope(Job() + steps)
        private var listeners = 0L
        private val store = fakePreferences(mapOf("ha_url" to HA, "ha_token" to "token", "notifications_enabled" to true))
        private val config = Config(Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            if (method.name.startsWith("registerOn")) listeners++
            if (method.name.startsWith("unregisterOn")) listeners--
            method.invoke(store.instance, *(args ?: emptyArray()))
        } as SharedPreferences)
        var view = Page("$HA/lovelace/0")
            private set
        /** The last notification still being delivered. */
        var sent: Job? = null
        private val dead = Dead()
        private val loads = PanelAssistantFilterLoadOwner(PanelAssistantFilterReporter())
        private val documents = mutableListOf<EntityObserverDocumentBridge>()
        private var scripts = 0L
        private val assets = HashMap<String, String>()
        private val host = object : DashboardFrontendBridge.Host {
            override fun rendererCurrent(generation: Long) = true
            override fun routeCurrent() = true
            override fun currentWeb() = view
            override fun frontendConnected() = true
            override fun entityFilterLease(): EntityFilterTelemetry.Lease? = null
            override fun prepareObserverDocument(view: DashboardSurface, lease: EntityFilterTelemetry.Lease?) = true
            override fun onConnectionStatus(event: ExternalBusProtocol.ConnectionEvent, generation: Long, session: ExternalBusController.Session) {
                if (event == ExternalBusProtocol.ConnectionEvent.CONNECTED) bridge.connected(session) else bridge.disconnected(session)
            }
            override fun onThemeUpdate(generation: Long, session: ExternalBusController.Session) = Unit
            override fun onAuthRejected(generation: Long) = Unit
            override fun openConfigScreen() = Unit
        }
        private val platform = object : ObserverWebView() {
            override fun supported(view: DashboardSurface, feature: String) = true
            // Source-text reason: the shipped scripts are installed as they are.
            override fun source(view: DashboardSurface, asset: String) =
                assets.getOrPut(asset) { File("src/main/assets/$asset").readText() }
            override fun listener(view: DashboardSurface, origins: Set<String>, listener: SurfaceMessageListener) = Unit
            override fun removeListener(view: DashboardSurface) = Unit
            override fun script(view: DashboardSurface, source: String, origins: Set<String>): SurfaceScript {
                scripts++
                var live = true
                return SurfaceScript { if (live) scripts--; live = false }
            }
        }
        val bridge: DashboardFrontendBridge = DashboardFrontendBridge(
            DashboardRendererRig.allocate(Handler::class.java), scope, host,
            { _ -> EntityObserverDocumentBridge.create(PanelAssistantFilterObserverPort(loads) { null }).also { documents += it } },
            platform,
        )

        fun gauges() = arrayOf(
            posted(),
            Churn.Gauge("command timeouts") { (field(bridge, "busTimeouts") as Map<*, *>).size.toLong() },
            Churn.Gauge("commands unanswered") { (field(bridge, "externalBus") as ExternalBusController).pendingCount().toLong() },
            Churn.Gauge("login requests") { (field(bridge, "authQueue") as BoundedAuthQueue<*>).retainedCount().toLong() },
            Churn.Gauge("notification tokens") { (field(admission(), "pending") as Map<*, *>).size.toLong() },
            Churn.Gauge("settings listeners") { listeners },
            Churn.Gauge("page scripts") { scripts },
            Churn.Gauge("observer documents open") {
                documents.removeAll { field(it, "closed") == true }
                documents.size.toLong()
            },
            Churn.Gauge("page jobs") { scope.children() },
            dead.gauge(),
        )

        private fun admission() = field(bridge, "notificationAdmission") as PanelNotificationAdmission
        private fun listenersInstalled() = DashboardFrontendBridge::class.java.getDeclaredField("v2ListenerView")
            .apply { isAccessible = true }.set(bridge, view)

        fun newView() { dead += view; view = Page("$HA/lovelace/0") }

        fun create() {
            listenersInstalled()
            bridge.openDocumentForCreate(config, 1)
            bridge.installLearningScripts(view, config)
        }

        fun reload() {
            listenersInstalled()
            bridge.openDocumentForNavigation(view, config, 1)
            view.calls.clear()
            view.scripts.clear()
        }

        private fun external(message: String) = bridge.onExternalMessage(view, message, HA, true) {}

        /** One page's life, ending at a different point of its unfinished work each time. */
        fun use(i: Int) {
            external("""{"type":"externalBus","payload":{"type":"connection-status","payload":{"event":"connected"}}}""")
            bridge.onPanelMessage(view, """{"type":"notificationRendererReady","payload":{"ready":true,"version":2}}""", HA, true)
            // Commands: some answered, some refused, some timed out, some still waiting when the page goes.
            repeat(1 + i % 11) { bridge.navigate("lovelace/$i-$it") }
            view.ids("navigate").take(i % 4).forEach {
                external("""{"type":"externalBus","payload":{"id":$it,"type":"result","success":${i % 2 == 0}}}""")
            }
            if (i % 5 == 0) bridge.updateKioskPreference(i % 2 == 0)
            // The page asks for a login, more often than it can be answered.
            repeat(i % 4) {
                external("""{"type":"getExternalAuth","payload":{"callback":"externalAuthSetToken","force":${it == 1}}}""")
            }
            notify(i)
            // The observer script asks to start; the page may go before it is answered.
            documents.lastOrNull()?.let { document ->
                scope.launch { document.receive(BEGIN.replace("DOC", document.document).replace("ID", "${i + 1}")) }
                steps.drain(i % 5)
            }
            if (i % 6 == 0) SystemClock.advanceSensorTest(6_000)
            if (i % 3 == 0) steps.settle(scope)
        }

        /** A notification: shown, declined by the page, dropped by its deadline, or left with a page that goes. */
        private fun notify(i: Int) {
            var wanted = true
            val sent = scope.launch {
                PanelNotificationRuntime.deliver(PanelNotification("n$i", "Door", null), config.haAuthSnapshot().stableOwner()) { wanted }
            }.also { this.sent = it }
            steps.until("the notification is handed to the page") {
                sent.isCompleted || view.scripts.any { "a.take(" in it.first }
            }
            val (script, answered) = view.scripts.last { "a.take(" in it.first }
            val token = checkNotNull(TOKEN.find(script)).groupValues[1]
            when (i % 6) {
                0, 1 -> { // shown, or declined
                    check(admission().take(token))
                    answered?.onReceiveValue("true")
                    admission().finish(token, accepted = i % 6 == 0)
                    wanted = i % 6 == 0
                }
                2 -> answered?.onReceiveValue("false").also { wanted = false } // no renderer was mounted after all
                3 -> { admission().take(token); sent.cancel() } // the deadline passed while the page had it
                4 -> admission().take(token).also { wanted = false } // the page goes with it
                else -> wanted = false // the page goes before it ever ran the script
            }
            if (i % 6 < 4) steps.until("the notification ends") { sent.isCompleted }
        }

        override fun close() { bridge.teardown(); loads.close(); scope.cancel() }
    }

    private companion object {
        const val HA = DashboardRendererRig.HA
        val ID = Regex("\"id\":(\\d+)")
        val TOKEN = Regex("a\\.take\\(\"([^\"]+)\"\\)")
        const val BEGIN = """{"v":1,"document":"DOC","id":ID,"method":"begin","params":{"request":"r","dashboard":"lovelace","view":"main"}}"""

        fun field(owner: Any, name: String): Any? = generateSequence<Class<*>>(owner.javaClass) { it.superclass }
            .firstNotNullOf { type -> type.declaredFields.firstOrNull { it.name == name } }
            .apply { isAccessible = true }.get(owner)

        fun CoroutineScope.children() = coroutineContext.job.children.count().toLong()
        fun DashboardRendererRig.session() = field(bridge, "session") as ExternalBusController.Session

        /** Runnables waiting on the main thread's queue. */
        fun posted() = Churn.Gauge("posted runnables", allowance = 2) {
            val timeline = (SystemClock::class.java.getDeclaredField("active").apply { isAccessible = true }.get(null) as ThreadLocal<*>).get()
            (field(checkNotNull(timeline), "pending") as PriorityQueue<*>).size.toLong()
        }
    }
}
