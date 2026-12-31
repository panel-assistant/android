package io.panelassistant.android.http

import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.CompanionDb
import io.panelassistant.android.control.DensityController
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.PrivilegedRouteObservation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** How old a diagnostics report may be when somebody asks for one. */
class DiagnosticReportFreshnessTest {
    @Volatile private var now = 0L
    private val builds = AtomicInteger()
    @Volatile private var hold = CountDownLatch(0)
    private val scope = CoroutineScope(SupervisorJob())
    private val threads = Executors.newFixedThreadPool(2)

    private fun observations(diagWaitMs: Long = 20_000L) = ManagementObservations(
        object : android.content.ContextWrapper(null) {},
        DensityController(canSu = false),
        { error("the seeded snapshot stands") },
        { _, _ ->
            val build = builds.incrementAndGet()
            hold.await(20, TimeUnit.SECONDS)
            "report $build\n"
        },
        scope,
        { false },
        nowMs = { now },
        root = FakeRootShell(available = false, runResult = false),
        helperRootProbe = { false },
        diagWaitMs = diagWaitMs,
    ).apply {
        snapCache.set(ManagementSnapshot(
            emptyMap(), emptyMap(), Capabilities(), emptyList(), PrivilegedRouteObservation(false, false), null, null, 1f, false,
        ))
        companionServerCache.set(CompanionDb.ServerObservation.EMPTY)
        assertEquals("report 1\n", diagStaleOk())
    }

    @After fun close() {
        hold.countDown()
        threads.shutdownNow()
        scope.cancel()
    }

    @Test fun `after a quiet spell the first request gets a new report`() {
        val observations = observations()

        now += 3 * 24 * 60 * 60_000L

        assertEquals("report 2\n", observations.diagStaleOk())
    }

    @Test fun `a recent report is answered without waiting for its refresh`() {
        val observations = observations()
        hold = CountDownLatch(1)

        now += 10_000L
        assertEquals("report 1\n", observations.diagStaleOk())
        assertEquals("a report seconds old is not rebuilt", 1, builds.get())
        now += 20_000L
        assertEquals("report 1\n", observations.diagStaleOk())
    }

    @Test fun `two requests after a quiet spell share one build`() {
        val observations = observations()
        hold = CountDownLatch(1)
        now += 120_000L

        val answers = List(2) { threads.submit(Callable { observations.diagStaleOk() }) }
        while (builds.get() < 2) Thread.sleep(5)
        hold.countDown()

        assertEquals(listOf("report 2\n", "report 2\n"), answers.map { it.get(20, TimeUnit.SECONDS) })
        assertEquals(2, builds.get())
    }

    @Test fun `a build that hangs gives the last report, and starts no second build`() {
        val observations = observations(diagWaitMs = 50L)
        hold = CountDownLatch(1)
        now += 120_000L

        assertEquals("report 1\n", observations.diagStaleOk())
        while (builds.get() < 2) Thread.sleep(5)
        repeat(2) { assertEquals("report 1\n", observations.diagStaleOk()) }

        assertEquals(2, builds.get())
    }
}
