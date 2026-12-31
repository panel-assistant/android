package io.panelassistant.android.sensors

import org.junit.Assert.*
import org.junit.Test

class HaLifecycleCoordinatorTest {
    private var now = 0L
    private val seen = mutableListOf<Int>()

    private fun coordinator() = HaLifecycleCoordinator(
        lifecycle = HaLifecycle(backOnlineWindowMs = 8_000L),
        nowMs = { now },
        onChanged = { seen += 1 },
    )

    @Test fun setupUpdatesPublishWithoutLosingTheFirstPhaseBoundaryOrExtendingExpiry() {
        val c = coordinator()
        val shutdown = HaLifecycleNotice(HaLifecyclePhase.SHUTTING_DOWN, HaLifecycleReason.RESTART, 0L, 60000L)
        val starting = shutdown.copy(phase = HaLifecyclePhase.STARTING)
        c.onNativeNotice(shutdown)
        val episode = c.snapshot().episode
        now = 1500
        c.onNativeSocketAuthenticated()
        now = 3000
        c.onNativeNotice(starting)
        val before = seen.size
        c.onNativeNotice(starting.copy(startingIntegrations = listOf("Weather")))
        assertEquals(before + 1, seen.size)
        c.onNativeSocketAuthenticated()
        val snap = c.snapshot()
        assertEquals(listOf("Weather"), snap.startingIntegrations)
        assertEquals(episode, snap.episode)
        assertEquals(1500L, snap.stoppingMs)
        assertEquals(3000L, snap.elapsedMs)
        now = HaLifecycle.NOTICE_LIMIT_MS
        c.onNativeNotice(starting)
        assertEquals(HaLifecycleState.NORMAL, c.snapshot().state)
        assertNull(c.snapshot().stoppingMs)
        c.onNativeNotice(shutdown)
        assertTrue(c.snapshot().episode > episode)
        now += 1250
        c.onNativeNotice(starting)
        assertEquals(1250L, c.snapshot().stoppingMs)
        c.onNativeNotice(shutdown.copy(phase = HaLifecyclePhase.READY))
        assertEquals(1250L, c.snapshot().stoppingMs)
        c.onNativeNotice(starting)
        assertNull(c.snapshot().stoppingMs)
    }

    @Test fun repeatedIdenticalSignalsDoNotRenotifyTheListener() {
        val c = coordinator()
        repeat(5) { c.onNativeDisconnected() }
        assertEquals(1, seen.size)
        assertEquals(HaLifecycleState.CONNECTION_LOST, c.snapshot().state)
    }

    @Test fun thePublishDecisionNeverGoesBackwardsAndNeverRepeatsItself() {
        val older = HaLifecycle.Snapshot(HaLifecycleState.SHUTTING_DOWN, 3L, 0L)
        val newer = HaLifecycle.Snapshot(HaLifecycleState.BACK_ONLINE, 4L, 8_000L)
        assertTrue(lifecyclePublishDecision(newer, older))
        assertFalse("an older revision must lose, even though it renders differently",
            lifecyclePublishDecision(older, newer))
        assertFalse("a rendering-identical snapshot must not renotify",
            lifecyclePublishDecision(newer.copy(revision = 9L), newer))
    }

    @Test fun theRemainingLifetimeIsNotPartOfTheRenderingIdentity() {
        val early = HaLifecycle.Snapshot(HaLifecycleState.BACK_ONLINE, 4L, 8_000L)
        val late = early.copy(revision = 5L, backOnlineRemainingMs = 1_000L)
        assertFalse(
            "a notice merely aging is not a new fact and must not renotify",
            lifecyclePublishDecision(late, early),
        )
    }
}
