package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.assist.WakeClips
import io.panelassistant.android.bindAcceptedHello
import io.panelassistant.android.endWakeClipConsent
import io.panelassistant.android.haRouteEpoch
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateNamespacePersistence
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.serviceConfigurationListener
import io.panelassistant.android.transportDemandRefresh
import io.panelassistant.android.util.LatestOperationPolicy
import io.panelassistant.android.util.ServiceRuntimeOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Invariant: a session's accepted hello and another owner that meets it at the configuration lock both finish. The
 * settings listener runs inside each configuration commit, so an owner it calls never calls back into a commit, or
 * into an owner that commits, while it holds the lock the listener needs. Each collision is forced on two real threads
 * through the real owners and the real SQLite-backed preferences.
 */
internal class PanelJoinLockOrderTest : PanelAssistantTransportOwnerFixtures() {
    @get:Rule val temporary = TemporaryFolder()

    private class Disk : StateNamespacePersistence {
        override fun initialize(): Map<String, Any> = emptyMap()
        override fun persist(mutation: StateMutation) = true
        override fun replace(snapshot: Map<String, Any>) = true
    }

    private val config = Config(SqliteStatePreferences(Disk(), Executors.newSingleThreadExecutor { task ->
        Thread(task, "join-lock-order-writer").apply { isDaemon = true }
    })).also { config ->
        assertTrue(config.durableCommit {
            putString("panel_id", "test-panel")
            putString("dashboard_package", "external.dashboard")
            putString("ha_url", URL)
            putString("ha_token", "access")
            putString("ha_refresh_token", "refresh")
        })
    }

    /** What went wrong on another thread: a side that never arrived, or one that froze. */
    private val problems = CopyOnWriteArrayList<String>()

    private fun CountDownLatch.meet(side: String) {
        if (!await(5, TimeUnit.SECONDS)) problems += "$side never came"
    }

    /**
     * Runs the call that needs the other side's lock on a thread of its own, waiting as the caller would. If the two
     * freeze, the caller gives up and lets its locks go, so the test reports it and the worker's later tests still run.
     */
    private fun unlessFrozen(call: String, work: () -> Unit) {
        val thread = Thread(work, call).apply { isDaemon = true; start() }
        thread.join(5_000)
        if (thread.isAlive) problems += "$call froze"
    }

    private fun eventually(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    /** The panel's first hello teaches it a route while the runtime lane publishes the demand it read just before. */
    @Test(timeout = 60_000)
    fun aFirstBindingDuringANetworkReconfigurationDoesNotFreezeTheApp() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val collide = AtomicBoolean()
        val laneRead = CountDownLatch(1)
        val helloCommitted = CountDownLatch(1)
        val lanePublishing = CountDownLatch(1)
        lateinit var lane: Thread
        lateinit var transport: PanelAssistantTransportOwner
        lateinit var refresh: () -> Unit
        val runtime = ServiceRuntimeOwner(
            Unit, "join-lock-order-runtime",
            latestOperation = LatestOperationPolicy(operation = { refresh() }),
        )
        val demandRefresh = config.transportDemandRefresh({ IDENTITY }) { publish ->
            val colliding = collide.compareAndSet(true, false)
            if (colliding) {
                lane = Thread.currentThread()
                laneRead.countDown()
                helloCommitted.meet("the hello's commit")
            }
            runtime.runIfRunning {
                if (colliding) lanePublishing.countDown()
                publish()
            }
        }
        refresh = { demandRefresh.refresh { transport.replaceDemand(it) } }
        val listener = serviceConfigurationListener(reconfigure = {
            if (helloCommitted.count > 0) {
                helloCommitted.countDown()
                lanePublishing.meet("the lane's publication")
                if (!eventually { lane.state == Thread.State.BLOCKED }) problems += "the lane never waited for the hello"
            }
            // As ServiceNetworkLane.reconfigure asks for its latest configuration work.
            unlessFrozen("the hello's request to the runtime lane") {
                runtime.requestLatest()
                runtime.pendingLatestCount()
            }
        }) {}
        config.registerChangeListener(listener)
        val sessions = CopyOnWriteArrayList<Long>()
        val bound = CountDownLatch(1)
        transport = PanelAssistantTransportOwner(
            scope = scope,
            auth = HaApiSessionProvider {
                val route = HaConnectionRoutes.current(config)
                HaApiSession(URL, "access", owner = route.owner, route = route)
            },
            connector = { _, _ -> FakeConnection(::answer) },
            jitter = { 0 },
            log = {},
            observeForHello = { true },
            onConnection = { session, accepted, whileCurrent ->
                sessions += requireNotNull(session.route).epoch
                laneRead.meet("the lane's read")
                bindAcceptedHello(config, session.route, accepted, whileCurrent = whileCurrent) { emptyList() }
                    .also { bound.countDown() }
            },
        )
        try {
            assertTrue(runtime.start {}.get(5, TimeUnit.SECONDS))
            refresh()
            assertTrue("the panel says hello", eventually { sessions.isNotEmpty() })
            // Any setting that reconfigures the network, such as the HTTP port.
            collide.set(true)
            runtime.requestLatest()
            assertTrue("the hello commits its binding", bound.await(20, TimeUnit.SECONDS))
            assertEquals(emptyList<String>(), problems.toList())
            assertTrue("the learned route reaches the transport", eventually {
                sessions.lastOrNull() == 1L && transport.status.phase == PanelAssistantTransportPhase.CONNECTED
            })
            assertEquals(1L, config.haRouteEpoch())
        } finally {
            config.unregisterChangeListener(listener)
            transport.close()
            runtime.shutdown(2_000) {}
            scope.cancel()
        }
    }

    private fun answer(frame: JSONObject, connection: FakeConnection) {
        if (frame.getString("type") != "panel_assistant/hello") return Ha.accepting()(frame, connection)
        val result = JSONObject().put("protocol", 5).put("session", "opaque-session").put("capabilities", JSONArray())
            .put("integration", JSONObject().put("version", "1.0.0"))
            .put("connection", JSONObject().put("instance_id", "a".repeat(32)).put("user_id", "b".repeat(32)).put("urls", JSONArray(listOf(URL))))
        connection.inbound.trySend(
            JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", true).put("result", result).toString(),
        )
    }

    /**
     * The first hello after a change of account ends the earlier account's wake-clip opt-in, while the owner saves
     * [until] for the new one unless it is null. Returns the clips after both finished.
     */
    private fun grantToAnotherAccount(until: Long?): WakeClips {
        val ending = CountDownLatch(1)
        val saving = CountDownLatch(1)
        val clips = WakeClips(
            temporary.newFolder("wake-clips"),
            until = { config.voiceWakeClipsUntil },
            versionCode = 1,
            configuredOwner = { HaConnectionRoutes.ownerKey(config) },
            endConsent = { unclaimed ->
                ending.countDown()
                if (until != null) saving.meet("the save")
                unlessFrozen("ending the earlier opt-in") { config.endWakeClipConsent(unclaimed) }
            },
        )
        val save = AtomicBoolean()
        val listener = serviceConfigurationListener(reconfigure = {}, wakeClipsChanged = {
            if (save.compareAndSet(true, false)) {
                saving.countDown()
                ending.meet("the end of the earlier opt-in")
            }
            clips.consentChanged()
        }) {}
        config.registerChangeListener(listener)
        val spec = config.specOf("voice_wake_clips_until")
        config.setRaw(spec, "${System.currentTimeMillis() + 3_600_000L}")
        clips.grant(true, HaConnectionRoutes.ownerKey(config))
        assertTrue("the earlier account opted in", clips.collecting())
        assertTrue(config.durableCommit { putString("ha_refresh_token", "another-account") })
        // The hello names its owner before the save holds the configuration lock, as the transport's demand does.
        val hello = Thread({ clips.grant(true, HaConnectionRoutes.ownerKey(HaConnectionRoutes.current(config).owner)) }, "accepted-hello")
        hello.start()
        ending.meet("the end of the earlier opt-in")
        if (until != null) {
            save.set(true)
            config.setRaw(spec, "$until")
        }
        hello.join()
        assertEquals(emptyList<String>(), problems.toList())
        config.unregisterChangeListener(listener)
        return clips
    }

    @Test(timeout = 60_000)
    fun anOptInSavedAsAnotherAccountsHelloArrivesSurvivesIt() {
        val until = System.currentTimeMillis() + 7_200_000L
        val clips = grantToAnotherAccount(until)
        assertEquals("the new account's end time stays", until, config.voiceWakeClipsUntil)
        assertTrue("the new account's clips are kept", clips.collecting())
    }

    @Test(timeout = 60_000)
    fun anotherAccountsHelloEndsTheEarlierOptIn() {
        val clips = grantToAnotherAccount(null)
        assertEquals(0L, config.voiceWakeClipsUntil)
        assertFalse(clips.collecting())
    }

    private companion object {
        const val URL = "https://ha.example"
    }
}
