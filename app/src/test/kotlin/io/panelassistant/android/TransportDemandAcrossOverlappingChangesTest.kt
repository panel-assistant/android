package io.panelassistant.android

import io.panelassistant.android.panelassistant.PanelAssistantHelloIdentity
import io.panelassistant.android.panelassistant.PanelAssistantTransportDemand
import io.panelassistant.android.util.ServiceRuntimeOwner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Two credential changes whose transport refreshes overlap never move the transport back to an older credential,
 * and it ends on the one committed last. Each refresh is the service's own (`Config.transportDemandRefresh`, as
 * `ServiceHaLinks.refreshPanelAssistantTransport` builds it) over the panel's real configuration, publishing through
 * the real service runtime owner.
 */
class TransportDemandAcrossOverlappingChangesTest {
    private val config = Config(fakePreferences(
        mapOf("ha_url" to "https://ha.example", "ha_refresh_token" to "account-a", "ha_client_id" to "https://client.example/"),
    ).instance)
    private val identity = PanelAssistantHelloIdentity(did = "00112233445566778899aabbccddeeff", appVersion = "1", appVersionCode = 1)

    /**
     * The cutover refresh's thread pauses as its read begins: the panel identity is the first thing the demand read
     * takes, before the credential.
     */
    @Volatile private var pausedReader: Thread? = null
    private val readerPaused = CountDownLatch(1)
    private val releaseReader = CountDownLatch(1)
    private fun panelIdentity(): PanelAssistantHelloIdentity {
        if (Thread.currentThread() === pausedReader) {
            pausedReader = null
            readerPaused.countDown()
            releaseReader.await(5, TimeUnit.SECONDS)
        }
        return identity
    }
    private val owner = ServiceRuntimeOwner(Unit, "transport-demand-test")
    private val published = Collections.synchronizedList(mutableListOf<String?>())
    private val failures = CopyOnWriteArrayList<Throwable>()

    /** The Configure refresh's thread pauses after its read, before it publishes; set before that thread starts. */
    @Volatile private var pausedPublisher: Thread? = null
    private val publisherReady = CountDownLatch(1)
    private val releasePublisher = CountDownLatch(1)

    private val refresh = config.transportDemandRefresh(::panelIdentity) { publish ->
        if (Thread.currentThread() === pausedPublisher) {
            publisherReady.countDown()
            releasePublisher.await(5, TimeUnit.SECONDS)
        }
        owner.runIfRunning { publish() }
    }

    /** The route epoch each account's commit leaves behind: a credential change starts a new route generation. */
    private val epochOf = mapOf("account-a" to 0L, "account-b" to 1L)

    private fun publish(demand: PanelAssistantTransportDemand?) {
        val account = demand?.credential?.refreshToken
        // The credential and the route epoch come from the same commit, never one from each side of a change.
        if (demand == null || epochOf[account] != demand.routeEpoch) failures += AssertionError("torn demand: $account at ${demand?.routeEpoch}")
        published += account
    }

    private fun worker(name: String, body: () -> Unit) = Thread({
        try { body() } catch (failure: Throwable) { failures += failure }
    }, name)

    private fun commitAccount(token: String) {
        assertTrue(config.applyBatch { config.setHaRefreshToken(token) })
        assertEquals(epochOf[token], config.haRouteEpoch())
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

    private fun finished(vararg threads: Thread) {
        threads.forEach { it.join(5_000) }
        threads.forEach { assertFalse("${it.name} hung", it.isAlive) }
        assertEquals("no refresh failed", emptyList<Throwable>(), failures.toList())
    }

    /** The transport never goes back to an older account once it published a newer one. */
    private fun neverBack(sequence: List<String?>) {
        val firstB = sequence.indexOf("account-b")
        assertTrue("account B is published: $sequence", firstB >= 0)
        assertFalse("account A is published after account B: $sequence", "account-a" in sequence.drop(firstB))
    }

    @After fun stop() {
        releaseReader.countDown()
        releasePublisher.countDown()
        owner.shutdown(2_000) {}
    }

    @Test fun aCutoverRefreshThatReadsLateNeverLetsAnEarlierConfigureReadReplaceIt() {
        running()
        // The cutover's refresh starts first and stops as its read begins.
        val cutover = worker("cutover-refresh") { refresh.refresh(::publish) }
        pausedReader = cutover
        cutover.start()
        assertTrue("the cutover refresh reaches its read", readerPaused.await(5, TimeUnit.SECONDS))
        // A Configure refresh starts next; it stops before it publishes.
        val configure = worker("configure-refresh") { refresh.refresh(::publish) }
        pausedPublisher = configure
        configure.start()
        awaitStopped(configure)
        // The Configure save commits account B; its own queued refresh runs only later.
        val releaseQueued = CountDownLatch(1)
        val save = worker("configure-save") {
            commitAccount("account-b")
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
        finished(cutover, configure, save)
        neverBack(published.toList())
        assertEquals("the transport ends on the account committed last", "account-b", published.last())
    }

    @Test fun anOlderReadThatPublishesLastDoesNotReplaceTheNewerAccount() {
        running()
        // The cutover's refresh reads account A and stops before publishing.
        val cutover = worker("cutover-refresh") { refresh.refresh(::publish) }
        pausedPublisher = cutover
        cutover.start()
        assertTrue(publisherReady.await(5, TimeUnit.SECONDS))
        // A Configure save commits account B, and its refresh publishes.
        commitAccount("account-b")
        refresh.refresh(::publish)
        releasePublisher.countDown()
        finished(cutover)
        assertEquals(listOf<String?>("account-b"), published.toList())
    }

    @Test fun controlRefreshesThatPublishInReadOrderEndOnTheNewerAccount() {
        running()
        refresh.refresh(::publish)
        commitAccount("account-b")
        refresh.refresh(::publish)
        assertEquals(listOf<String?>("account-a", "account-b"), published.toList())
        assertEquals(emptyList<Throwable>(), failures.toList())
    }

    @Test fun controlNothingIsPublishedBeforeTheServiceRuns() {
        refresh.refresh(::publish)
        assertEquals(emptyList<String?>(), published.toList())
    }
}
