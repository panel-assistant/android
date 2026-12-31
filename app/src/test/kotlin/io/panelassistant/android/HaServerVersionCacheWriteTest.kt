package io.panelassistant.android

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The renderer records the Home Assistant version its compatibility check verified through
 * [recordHaServerVersion]. That write is a durable commit under [Config.CONFIG_LOCK]; while a background
 * transaction holds the lock, the renderer's caller must return at once and leave the owned check and
 * the commit to a worker.
 */
class HaServerVersionCacheWriteTest {
    private val release = CountDownLatch(1)

    @After fun tearDown() {
        release.countDown()
    }

    @Test fun callerReturnsWhileAnotherThreadHoldsTheConfigLockAndTheWriteLandsAfter() {
        val prefs = fakePreferences(initial = mapOf("ha_url" to "https://ha.example"))
        val config = Config(prefs.instance)
        holdConfigLock()

        val job = recordFromRendererThread(config, "https://ha.example", "2026.4.2")

        assertNull(config.cachedHaServerVersion("https://ha.example"))
        release.countDown()
        runBlocking { withTimeout(5_000) { job.join() } }
        assertEquals("2026.4.2", config.cachedHaServerVersion("https://ha.example"))
    }

    @Test fun anAddressChangeBeforeTheWorkerRunsFailsTheOwnedCheck() {
        val prefs = fakePreferences(initial = mapOf("ha_url" to "https://ha.example"))
        val config = Config(prefs.instance)
        holdConfigLock()

        val job = recordFromRendererThread(config, "https://ha.example", "2026.4.2")
        prefs.values["ha_url"] = "https://other.example"
        release.countDown()
        runBlocking { withTimeout(5_000) { job.join() } }

        assertNull(config.cachedHaServerVersion("https://ha.example"))
        assertNull(config.cachedHaServerVersion("https://other.example"))
    }

    @Test fun anAddressChangeBeforeTheCallFailsTheOwnedCheck() {
        val prefs = fakePreferences(initial = mapOf("ha_url" to "https://other.example"))
        val config = Config(prefs.instance)

        val job = recordFromRendererThread(config, "https://ha.example", "2026.4.2")
        runBlocking { withTimeout(5_000) { job.join() } }

        assertNull(config.cachedHaServerVersion("https://ha.example"))
        assertNull(config.cachedHaServerVersion("https://other.example"))
    }

    @Test fun theFallbackReadWaitsForAnEarlierQueuedObservation() {
        val prefs = fakePreferences(initial = mapOf("ha_url" to "https://ha.example"))
        val config = Config(prefs.instance)
        assertTrue(config.setHaServerVersionIfOwned("https://ha.example", "2026.4.2"))
        holdConfigLock()

        val write = recordFromRendererThread(config, "https://ha.example", "2025.1.0")
        val read = readBehindWrite(write) { config.cachedHaServerVersionAfterWrites("https://ha.example") }
        assertEquals("2025.1.0", read)
    }

    @Test fun onlyAnOutageThatAllowsTheCacheWaitsForQueuedObservations() {
        val prefs = fakePreferences(initial = mapOf("ha_url" to "https://ha.example"))
        val config = Config(prefs.instance)
        assertTrue(config.setHaServerVersionIfOwned("https://ha.example", "2026.4.2"))
        holdConfigLock()
        val write = recordFromRendererThread(config, "https://ha.example", "2025.1.0")

        for (result in listOf(
            DashboardV2ProbeResult.UnsupportedHa("2025.1.0"),
            DashboardV2ProbeResult.Compatible("2026.4.2"),
            DashboardV2ProbeResult.Unavailable("offline", allowCachedVersion = false),
        )) {
            val answered = CountDownLatch(1)
            thread(isDaemon = true, name = "renderer-main") {
                runBlocking { config.fallbackHaServerVersion(result, "https://ha.example") }
                answered.countDown()
            }
            assertTrue("$result waited for the version cache", answered.await(5, TimeUnit.SECONDS))
        }

        val read = readBehindWrite(write) {
            config.fallbackHaServerVersion(DashboardV2ProbeResult.Unavailable("offline"), "https://ha.example")
        }
        assertEquals("2025.1.0", read)
    }

    private fun readBehindWrite(write: Job, read: suspend () -> String?): String? {
        val started = CompletableFuture<Deferred<String?>>()
        thread(isDaemon = true, name = "renderer-main") {
            runBlocking {
                // Publish only after the read suspends or returns. A synchronous lock wait times out below.
                started.complete(async(start = CoroutineStart.UNDISPATCHED) { read() })
            }
        }
        val answer = started.get(5, TimeUnit.SECONDS)
        assertFalse("the fallback answered before the queued observation", answer.isCompleted)
        release.countDown()
        val version = runBlocking { withTimeout(5_000) { answer.await() } }
        assertTrue(write.isCompleted)
        return version
    }

    private fun holdConfigLock() {
        val held = CountDownLatch(1)
        thread(isDaemon = true, name = "config-transaction") {
            synchronized(Config.CONFIG_LOCK) {
                held.countDown()
                release.await()
            }
        }
        assertTrue(held.await(5, TimeUnit.SECONDS))
    }

    /** Calls the entry from a stand-in renderer thread and requires it to return within a bound, so a
     *  caller that takes the lock itself fails by assertion instead of hanging the suite. */
    private fun recordFromRendererThread(config: Config, url: String, version: String): Job {
        val job = AtomicReference<Job>()
        val returned = CountDownLatch(1)
        thread(isDaemon = true, name = "renderer-main") {
            job.set(config.recordHaServerVersion(url, version))
            returned.countDown()
        }
        assertTrue(
            "the renderer thread waited on CONFIG_LOCK to record the version",
            returned.await(5, TimeUnit.SECONDS),
        )
        return job.get()
    }
}
