package io.panelassistant.android

import io.panelassistant.android.http.stageDirectCredentialSettings
import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.util.ServiceRuntimeOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Two credential changes whose transport refreshes overlap never move the transport back to an older credential,
 * and it ends on the one committed last. Each refresh is the service's own (`Config.transportDemandRefresh`, as
 * `ServiceHaLinks.refreshPanelAssistantTransport` builds it) over the panel's real configuration, publishing through
 * the real service runtime owner. The account changes are the real commits: Configure's credential staging and the
 * local-account cutover's commit, each followed by its own refresh as in production.
 */
class TransportDemandAcrossOverlappingChangesTest {
    private val config = Config(fakePreferences(mapOf(
        "ha_url" to ORIGIN, "ha_token" to "admin-access", "ha_refresh_token" to "account-a", "ha_client_id" to CLIENT,
        Config.WAVE_SWITCH_MIGRATED_PREF to true,
    )).instance).also { config ->
        assertTrue(HaConnectionRoutes.learn(
            config, HaConnectionRoutes.current(config), HaConnectionAdvertisement(INSTANCE, ADMIN_USER, listOf(ORIGIN)), "entry",
        ))
    }
    private val identity = PanelAssistantHelloIdentity(did = "00112233445566778899aabbccddeeff", appVersion = "1", appVersionCode = 1)
    private val owner = ServiceRuntimeOwner(Unit, "transport-demand-test")
    /** Each published demand as its account and route epoch. */
    private val published = Collections.synchronizedList(mutableListOf<Pair<String?, Long?>>())
    /** The route epoch each account's commit left behind. */
    private val epochOf = ConcurrentHashMap(mapOf("account-a" to config.haRouteEpoch()))
    private val failures = CopyOnWriteArrayList<Throwable>()

    /** A refresh's thread pauses as its read begins (the panel identity is the first thing the demand read takes). */
    @Volatile private var pausedReader: Thread? = null
    private val readerPaused = CountDownLatch(1)
    private val releaseReader = CountDownLatch(1)
    private fun pauseIfReader() {
        if (Thread.currentThread() === pausedReader) {
            pausedReader = null
            readerPaused.countDown()
            releaseReader.await(5, TimeUnit.SECONDS)
        }
    }

    /** A refresh's thread pauses after its read, before it publishes. */
    @Volatile private var pausedPublisher: Thread? = null
    private val publisherReady = CountDownLatch(1)
    private val releasePublisher = CountDownLatch(1)
    private val publishIfRunning: (() -> Unit) -> Boolean = { publish ->
        if (Thread.currentThread() === pausedPublisher) {
            publisherReady.countDown()
            releasePublisher.await(5, TimeUnit.SECONDS)
        }
        owner.runIfRunning { publish() }
    }

    private val refresh = config.transportDemandRefresh({ pauseIfReader(); identity }, publishIfRunning)

    private fun publish(demand: PanelAssistantTransportDemand?) {
        published += demand?.credential?.refreshToken to demand?.routeEpoch
    }

    private fun worker(name: String, body: () -> Unit) = Thread({
        try { body() } catch (failure: Throwable) { failures += failure }
    }, name)

    /** Configure's save of another account: the credential staging its batch commits. */
    private fun configureSaves(token: String) {
        assertTrue(config.applyBatch { stageDirectCredentialSettings(config, mapOf("ha_refresh_token" to token)) })
        assertEquals(token, config.haRefreshToken)
        epochOf[token] = config.haRouteEpoch()
    }

    /** The local-account cutover's commit to the panel's own account. */
    private fun cutoverCommits(token: String) {
        val candidate = HaAuthSnapshot(ORIGIN, "panel-access", token, System.currentTimeMillis() / 1_000 + 1_800, CLIENT)
        assertTrue(config.commitPanelLocalAccount(HaConnectionRoutes.current(config), candidate, INSTANCE, PANEL_USER) { true })
        assertEquals(token, config.haRefreshToken)
        epochOf[token] = config.haRouteEpoch()
    }

    private fun running() = assertTrue(owner.start {}.get(5, TimeUnit.SECONDS))

    /** Until [thread] is parked on a lock or latch, or has finished. */
    private fun awaitStopped(thread: Thread) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.state !in setOf(Thread.State.BLOCKED, Thread.State.WAITING, Thread.State.TIMED_WAITING, Thread.State.TERMINATED)) {
            assertTrue("$thread never stopped", System.nanoTime() < deadline)
            Thread.sleep(2)
        }
    }

    /** Every worker finished without a failure, and every published demand carries its own commit's route epoch. */
    private fun accounts(vararg threads: Thread): List<String?> {
        threads.forEach { it.join(5_000) }
        threads.forEach { assertFalse("${it.name} hung", it.isAlive) }
        assertEquals("no refresh failed", emptyList<Throwable>(), failures.toList())
        val sequence = published.toList()
        sequence.forEach { (account, epoch) -> assertEquals("the route epoch published with $account", epochOf[account], epoch) }
        return sequence.map { it.first }
    }

    /** The transport never goes back to an older account once it published [newer]. */
    private fun neverBack(sequence: List<String?>, newer: String) {
        val first = sequence.indexOf(newer)
        assertTrue("$newer is published: $sequence", first >= 0)
        assertEquals("only $newer is published after it: $sequence", setOf(newer), sequence.drop(first).toSet())
    }

    @After fun stop() {
        releaseReader.countDown()
        releasePublisher.countDown()
        owner.shutdown(2_000) {}
    }

    /**
     * The cutover's refresh starts first and stops as its read begins; a Configure refresh reads account A and stops
     * before publishing; Configure then saves account B and its own refresh queues. The cutover resumes, then the
     * Configure refresh, then the queued one.
     */
    @Test fun aRefreshThatReadsLateNeverLetsAnEarlierReadReplaceIt() {
        running()
        val cutover = worker("cutover-refresh") { refresh.refresh(::publish) }
        pausedReader = cutover
        cutover.start()
        assertTrue("the cutover refresh reaches its read", readerPaused.await(5, TimeUnit.SECONDS))
        val configure = worker("configure-refresh") { refresh.refresh(::publish) }
        pausedPublisher = configure
        configure.start()
        awaitStopped(configure)
        val releaseQueued = CountDownLatch(1)
        val save = worker("configure-save") {
            configureSaves("account-b")
            releaseQueued.await(5, TimeUnit.SECONDS)
            refresh.refresh(::publish)
        }
        save.start()
        awaitStopped(save)
        releaseReader.countDown()
        cutover.join(5_000)
        releasePublisher.countDown()
        configure.join(5_000)
        releaseQueued.countDown()
        val sequence = accounts(cutover, configure, save)
        neverBack(sequence, "account-b")
        assertEquals("the transport ends on the account committed last", "account-b", sequence.last())
    }

    /**
     * The same schedule with the refresh stopped before it takes the configuration lock, the last point before its
     * order and read are captured.
     */
    @Test fun aRefreshStoppedBeforeTheConfigurationLockNeverLetsAnEarlierReadReplaceIt() {
        val beforeLock = LatestReadPublication(
            read = { config.panelAssistantTransportDemand(identity) },
            coherently = { capture -> pauseIfReader(); config.synchronizedTransaction(capture) },
            publishIfRunning = publishIfRunning,
        )
        running()
        val cutover = worker("cutover-refresh") { beforeLock.refresh(::publish) }
        pausedReader = cutover
        cutover.start()
        assertTrue("the cutover refresh reaches the lock", readerPaused.await(5, TimeUnit.SECONDS))
        val configure = worker("configure-refresh") { beforeLock.refresh(::publish) }
        pausedPublisher = configure
        configure.start()
        assertTrue(publisherReady.await(5, TimeUnit.SECONDS))
        configureSaves("account-b")
        releaseReader.countDown()
        cutover.join(5_000)
        releasePublisher.countDown()
        val sequence = accounts(cutover, configure)
        neverBack(sequence, "account-b")
        assertEquals("the transport ends on the account committed last", "account-b", sequence.last())
    }

    /** A refresh reads account A and stops before publishing; the cutover commits the panel's account and refreshes. */
    @Test fun anOlderReadThatPublishesLastDoesNotReplaceTheCutoverAccount() {
        running()
        val older = worker("older-refresh") { refresh.refresh(::publish) }
        pausedPublisher = older
        older.start()
        assertTrue(publisherReady.await(5, TimeUnit.SECONDS))
        cutoverCommits("panel-refresh")
        refresh.refresh(::publish)
        releasePublisher.countDown()
        assertEquals(listOf<String?>("panel-refresh"), accounts(older))
    }

    @Test fun controlRefreshesThatPublishInReadOrderEndOnTheNewerAccount() {
        running()
        refresh.refresh(::publish)
        configureSaves("account-b")
        refresh.refresh(::publish)
        assertEquals(listOf<String?>("account-a", "account-b"), accounts())
    }

    @Test fun controlNothingIsPublishedBeforeTheServiceRuns() {
        refresh.refresh(::publish)
        assertEquals(emptyList<String?>(), accounts())
    }

    private companion object {
        const val ORIGIN = "https://ha.example"
        const val CLIENT = "https://panel.example/"
        const val INSTANCE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val ADMIN_USER = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val PANEL_USER = "dddddddddddddddddddddddddddddddd"
    }
}
