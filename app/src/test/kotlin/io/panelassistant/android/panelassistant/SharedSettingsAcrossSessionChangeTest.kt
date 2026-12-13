package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthSnapshot
import io.panelassistant.android.HaConnectionAdvertisement
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.commitPanelLocalAccount
import io.panelassistant.android.fakePreferences
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext

/**
 * A shared-settings apply admitted by one session never records after that session stopped being current: an
 * account cutover keeps its clearing, a successor's acknowledged revision stays, and a closed session writes
 * nothing. Driven through the session's own management requests and the panel's real settings store.
 */
class SharedSettingsAcrossSessionChangeTest {
    /** Holds every dispatched worker until the test runs it. */
    private class HeldDispatcher : CoroutineDispatcher() {
        val held = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { held.addLast(block) }
        fun runAll() { while (held.isNotEmpty()) held.removeFirst().run() }
    }

    private val config = Config(fakePreferences(mapOf(
        "ha_url" to ORIGIN, "ha_token" to "admin-access", "ha_refresh_token" to "admin-refresh", "ha_client_id" to CLIENT,
        Config.WAVE_SWITCH_MIGRATED_PREF to true,
    )).instance).also { config ->
        assertTrue(HaConnectionRoutes.learn(
            config, HaConnectionRoutes.current(config), HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(ORIGIN)), "entry",
        ))
    }
    private val store = PanelAssistantSharedSettingsStore.of(config)
    /** The transport's session generation; production passes `generation.get() == run`. */
    private val generation = AtomicLong(1)

    /** A started worker: it runs on its own thread, so the test can hold it before the store. */
    private val workerThread = AtomicReference<Thread>()
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "incumbent-apply").also(workerThread::set) }
    private val releaseStore = CountDownLatch(1)

    @After fun stop() {
        releaseStore.countDown()
        worker.shutdownNow()
    }

    private fun session(
        token: String,
        run: Long,
        dispatcher: CoroutineDispatcher,
        settings: PanelAssistantSharedSettingsStore = store,
    ) = PanelAssistantManagementRequests(
        CoroutineScope(dispatcher), PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }),
        PanelAssistantSession(5, token, listOf("management"), "1"), { 0L },
        sharedSettings = settings,
        route = HaConnectionRoutes.current(config),
        isSessionCurrent = { generation.get() == run },
    )

    private fun apply(token: String, id: String, revision: Long, binding: Pair<String, String>) = PanelAssistantSessionEvent.Manage(
        "$id-command", token, PanelAssistantTransportProtocol.MANAGE_SHARED_SETTINGS_APPLY, null, 10_000,
        JSONObject().put("id", id).put("revision", revision).put(
            "settings", JSONObject().put("gestures", JSONObject().put("bindings", JSONObject().put(binding.first, binding.second))),
        ),
    )

    private fun outcome(requests: PanelAssistantManagementRequests): String? =
        requests.next(1)?.let { JSONObject(it).getString("outcome") }

    /** What the next hello offers and the gesture record the panel acts on. */
    private fun panel(): String =
        "offer ${PanelAssistantSharedSettings.offer(store)}; gestures " +
            config.prefs.getString(PanelAssistantSharedSettingsStore.GESTURES_PREF, null)

    /**
     * Start the incumbent's apply and hold it before the shared-settings store: a helper holds the store's monitor, so
     * the started worker blocks entering it. Returns the release.
     */
    private fun startHeldBeforeTheStore(incumbent: PanelAssistantManagementRequests, event: PanelAssistantSessionEvent.Manage): () -> Unit {
        val holding = CountDownLatch(1)
        val holder = thread { synchronized(store) { holding.countDown(); releaseStore.await(5, TimeUnit.SECONDS) } }
        assertTrue(holding.await(5, TimeUnit.SECONDS))
        incumbent.onRequest(event)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (workerThread.get()?.state != Thread.State.BLOCKED) {
            assertTrue("the incumbent's worker must start and wait for the store", System.nanoTime() < deadline)
            Thread.sleep(5)
        }
        return {
            releaseStore.countDown()
            holder.join(5_000)
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun anAccountCutoverKeepsItsClearingOverTheOldSessionsWaitingApply() {
        val incumbent = session("old", 1, worker.asCoroutineDispatcher())
        val release = startHeldBeforeTheStore(incumbent, apply("old", "rev-old", 4, "edge_left" to "back"))
        // The real cutover commit, made in the old session while it is still current; the session is replaced later.
        val candidate = HaAuthSnapshot(ORIGIN, "panel-access", "panel-refresh", System.currentTimeMillis() / 1_000 + 1_800, CLIENT)
        assertTrue(config.commitPanelLocalAccount(HaConnectionRoutes.current(config), candidate, INSTANCE, PANEL_USER) { true })
        release()
        assertEquals("the old session's apply is not recorded", "failed", outcome(incumbent))
        assertEquals("offer {}; gestures null", panel())
        incumbent.close()
    }

    @Test fun aSocketRetryInTheSameGenerationKeepsTheSuccessorsRevision() {
        val incumbent = session("old", 1, worker.asCoroutineDispatcher())
        val release = startHeldBeforeTheStore(incumbent, apply("old", "rev-old", 4, "edge_left" to "back"))
        // The socket drops and the transport retries within the same generation: the old session's requests close
        // (PanelAssistantTransportOwner closes management as the session ends) and the successor acknowledges first.
        incumbent.close()
        val next = HeldDispatcher()
        // A second view of the same Config: production shares one store, whose monitor only serializes the two.
        val successor = session("next", 1, next, PanelAssistantSharedSettingsStore.of(config))
        successor.onRequest(apply("next", "rev-new", 5, "two_double_tap" to "lock"))
        next.runAll()
        assertEquals("applied", outcome(successor))
        release()
        assertEquals("""offer {"id":"rev-new","revision":5}; gestures {"two_double_tap":"lock"}""", panel())
        successor.close()
    }

    @Test fun aReconnectKeepsTheSuccessorsAcknowledgedRevision() {
        val old = HeldDispatcher()
        val incumbent = session("old", 1, old)
        incumbent.onRequest(apply("old", "rev-old", 4, "edge_left" to "back"))
        generation.set(2)
        val next = HeldDispatcher()
        val successor = session("next", 2, next)
        successor.onRequest(apply("next", "rev-new", 5, "two_double_tap" to "lock"))
        next.runAll()
        assertEquals("applied", outcome(successor))
        old.runAll()
        assertEquals("the incumbent's apply is not recorded", "failed", outcome(incumbent))
        assertEquals("""offer {"id":"rev-new","revision":5}; gestures {"two_double_tap":"lock"}""", panel())
        incumbent.close()
        successor.close()
    }

    /** Already held at the base: closing stops a request whose worker has not started. Kept as a bound. */
    @Test fun aClosedSessionsWaitingApplyWritesNothing() {
        val old = HeldDispatcher()
        val incumbent = session("old", 1, old)
        incumbent.onRequest(apply("old", "rev-old", 4, "edge_left" to "back"))
        incumbent.close()
        old.runAll()
        assertEquals("offer {}; gestures null", panel())
    }

    @Test fun controlTheCurrentSessionsApplyIsRecorded() {
        val held = HeldDispatcher()
        val current = session("current", 1, held)
        current.onRequest(apply("current", "rev-1", 1, "edge_left" to "back"))
        held.runAll()
        assertEquals("applied", outcome(current))
        assertEquals("""offer {"id":"rev-1","revision":1}; gestures {"edge_left":"back"}""", panel())
        current.close()
    }

    private companion object {
        const val ORIGIN = "https://ha.example"
        const val CLIENT = "https://panel.example/"
        const val INSTANCE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val ADMIN_USER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val PANEL_USER = "dddddddddddddddddddddddddddddddd"
    }
}
