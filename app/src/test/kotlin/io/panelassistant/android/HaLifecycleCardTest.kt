package io.panelassistant.android

import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The restart card, driven through the lifecycle tracker it reads: Panel Assistant notices arrive, the
 * tracker's own clock advances, and the card's step, track and times come from its snapshot.
 */
class HaLifecycleCardTest {
    private val max = HA_LIFECYCLE_PROGRESS_MAX

    private fun HaLifecycle.notice(phase: HaLifecyclePhase, nowMs: Long, elapsedMs: Long? = 0L, expectedMs: Long? = 100_000L) =
        onNativeNotice(HaLifecycleNotice(phase, HaLifecycleReason.RESTART, elapsedMs, expectedMs), nowMs)

    private fun cardAt(tracker: HaLifecycle, nowMs: Long, dashboardConnected: Boolean = false): HaLifecycleCard? {
        val snap = tracker.snapshot(nowMs)
        val state = haLifecycleNoticeState(snap, live(dashboardConnected)) ?: return null
        return haLifecycleCard(state, snap, dashboardConnected)
    }

    @Test fun aMeasuredRestartCountsDownWhileStoppingFillsTheFirstStep() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        val card = cardAt(tracker, 25_000L)!!
        assertEquals(HaRestartStep.STOPPING, card.step)
        assertEquals(75_000L, card.remainingMs)
        assertEquals(100_000L, card.usualMs)
        // One timeline over three parts: a quarter of the usual time is three quarters of the first part.
        assertEquals(listOf(max * 3 / 4, 0, 0), card.fills)
    }

    @Test fun panelsInTheSameStepShowTheSameTrack() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        // At 80% of the usual time the timeline is already in the last part, so a panel that reached
        // Reloading and one still Starting agree on the track; only the reloading one stops counting down.
        val reloading = cardAt(tracker, 80_000L, dashboardConnected = true)!!
        val starting = cardAt(tracker, 80_000L, dashboardConnected = false)!!
        assertEquals(HaRestartStep.RELOADING, reloading.step)
        assertEquals(HaRestartStep.STARTING, starting.step)
        assertEquals(listOf(max, max, max * 2 / 5), reloading.fills)
        assertEquals(reloading.fills, starting.fills)
        assertEquals(20_000L, starting.remainingMs)
        assertNull(reloading.remainingMs)
    }

    @Test fun reloadingAheadOfTheUsualTimeFillsTheStepsBehindAndStopsCountingDown() {
        // Maintainer, 2026-12-18: the pill jumped to Reloading while the bar stayed in Starting and the
        // countdown kept running, with the dashboard visibly redrawing.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        val starting = cardAt(tracker, 50_000L, dashboardConnected = false)!!
        assertEquals(listOf(max, max / 2, 0), starting.fills)
        assertEquals(50_000L, starting.remainingMs)
        assertEquals(R.string.ha_until_back, haLifecycleDetail(starting))
        // Halfway through the usual time this panel's dashboard reconnects.
        val reloading = cardAt(tracker, 50_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, reloading.step)
        assertEquals("every part behind the current step is full", listOf(max, max, 0), reloading.fills)
        assertNull("an estimate already beaten is not counted down", reloading.remainingMs)
        assertNull(reloading.overdueMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(reloading))
        // As time passes the current part follows the timeline and nothing goes back.
        var previous = reloading
        for (now in 51_000L..99_000L step 1_000L) {
            val next = cardAt(tracker, now, dashboardConnected = true)!!
            assertTrue("never backwards at $now", next.fills.indices.all { next.fills[it] >= previous.fills[it] })
            assertNull("the hero stays the step word at $now", next.remainingMs)
            previous = next
        }
        assertEquals(listOf(max, max, max * 97 / 100), previous.fills)
    }

    @Test fun startingAheadOfTheTimelineFillsStopping() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        // Home Assistant is starting at a fifth of the usual time, so stopping is done.
        val card = cardAt(tracker, 20_000L)!!
        assertEquals(listOf(max, 0, 0), card.fills)
        assertEquals("starting still counts down to the usual time", 80_000L, card.remainingMs)
    }

    @Test fun reloadingBehindTheUsualTimeKeepsTheTimelineAndShowsTheStep() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        // At 90% the timeline is already in the last part when the dashboard reconnects.
        val card = cardAt(tracker, 90_000L, dashboardConnected = true)!!
        assertEquals(listOf(max, max, max * 7 / 10), card.fills)
        assertNull(card.remainingMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(card))
    }

    @Test fun anOverdueRestartSitsFullAndCountsUpWithoutRunningBackwards() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 0L, expectedMs = 30_000L) }
        val card = cardAt(tracker, 54_000L)!!
        assertEquals("the usual time is used up; the step name and pill say where it is", listOf(max, max, max), card.fills)
        assertEquals(HaRestartStep.STARTING, card.step)
        assertNull(card.remainingMs)
        assertEquals(24_000L, card.overdueMs)
        assertEquals("+0:24", "+" + haLifecycleClock(card.overdueMs!!))
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(card))
        val reloading = cardAt(tracker, 54_000L, dashboardConnected = true)!!
        assertEquals("a late reload counts up too", 24_000L, reloading.overdueMs)
        assertEquals(listOf(max, max, max), reloading.fills)
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(reloading))
    }

    @Test fun anUnmeasuredRestartShowsItsStepWithNoCountdownOrPartialFill() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = null, expectedMs = null) }
        val card = cardAt(tracker, 20_000L)!!
        assertEquals(HaRestartStep.STARTING, card.step)
        assertEquals(listOf(max, 0, 0), card.fills)
        assertNull(card.remainingMs)
        assertNull(card.overdueMs)
        assertNull(card.usualMs)
        assertEquals(R.string.ha_not_measured, haLifecycleDetail(card))
        val reloading = cardAt(tracker, 20_000L, dashboardConnected = true)!!
        assertEquals(listOf(max, max, 0), reloading.fills)
        assertNull(reloading.remainingMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(reloading))
    }

    @Test fun aDashboardReconnectingWhileHomeAssistantStartsIsTheReloadingStep() {
        // Seen on hardware: the dashboard reconnected a minute before Home Assistant reported ready.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        val card = cardAt(tracker, 80_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, card.step)
        assertEquals(listOf(max, max, max * 2 / 5), card.fills)
        assertNull("the dashboard is redrawing, so the hero is the step, not a countdown", card.remainingMs)
        assertNull(card.restartedInMs)
        assertNull("the card closes once Home Assistant is ready with the dashboard connected",
            cardAt(tracker.apply { notice(HaLifecyclePhase.READY, 90_000L) }, 91_000L, dashboardConnected = true))
    }

    @Test fun aReloadPastTheUsualTimeSaysItIsLateInsteadOfStillReloading() {
        // Production 2026-10-09: dashboards reconnected within a minute, Home Assistant reported ready
        // 395 s after it stopped against a usual 113 s, and the card kept saying the dashboard was
        // reloading under a "+4:40" clock, so it looked frozen.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L, expectedMs = 113_000L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L, expectedMs = 113_000L)
        }
        val onTime = cardAt(tracker, 80_000L, dashboardConnected = true)!!
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(onTime))
        val late = cardAt(tracker, 395_000L - 1_000L, dashboardConnected = true)!!
        assertEquals(HaRestartStep.RELOADING, late.step)
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(late))
        assertNull("the card closes at ready with the dashboard connected",
            cardAt(tracker.apply { notice(HaLifecyclePhase.READY, 395_000L) }, 395_500L, dashboardConnected = true))
    }

    @Test fun backOnlineIsTheReloadingStepAndSaysHowLongTheRestartTook() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 50_000L)
            notice(HaLifecyclePhase.READY, 63_000L)
        }
        val card = cardAt(tracker, 67_000L)!!
        assertEquals(HaRestartStep.RELOADING, card.step)
        assertNull("no countdown once Home Assistant is up", card.remainingMs)
        assertEquals("past the usual time the track is full", listOf(max, max, max), card.fills)
        assertEquals(113_000L, card.restartedInMs)
    }

    @Test fun homeAssistantReadyEarlyFillsTheTrackOnEveryPanel() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 30_000L)
            notice(HaLifecyclePhase.READY, 30_000L)
        }
        // Ready at 60% of the usual time, with this panel's dashboard still to reconnect.
        assertEquals(listOf(max, max, max), cardAt(tracker, 31_000L)!!.fills)
    }

    @Test fun theReloadingStepEndsWhenTheDashboardReconnects() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.STARTING, 0L)
            notice(HaLifecyclePhase.READY, 10_000L)
        }
        val snap = tracker.snapshot(11_000L)
        assertEquals(HaLifecycleState.BACK_ONLINE, haLifecycleNoticeState(snap, null))
        assertEquals(HaLifecycleState.BACK_ONLINE, haLifecycleNoticeState(snap, live(frontendConnected = false)))
        assertNull(haLifecycleNoticeState(snap, live(frontendConnected = true)))
    }

    @Test fun anUnexplainedOutageHasNoTrack() {
        val tracker = HaLifecycle().apply { onDisconnected(0L) }
        val card = cardAt(tracker, 10_000L)!!
        assertNull(card.step)
        assertEquals(listOf(0, 0, 0), card.fills)
    }

    @Test fun timesAreExactNeverRoundedToAVaguerUnit() {
        assertEquals(HaExactDuration(null, 113L), haExactDuration(113_308L))
        assertEquals(HaExactDuration(null, 180L), haExactDuration(180_000L))
        assertEquals(HaExactDuration(6L, 20L), haExactDuration(380_000L))
        assertEquals("1:13", haLifecycleClock(72_100L))
        assertEquals("0:01", haLifecycleClock(1L))
    }

    @Test fun theScaleRuleGrowsWithASmallPanelButIsCappedAtTheLogicalDensity() {
        assertEquals(1f, PanelTokens.scale(480f, 1f), 0.001f)
        assertEquals(1.4125f, PanelTokens.scale(1200f, 1.4125f), 0.001f)
        assertEquals("a bigger screen alone does not grow the card", 1f, PanelTokens.scale(4000f, 1f), 0.001f)
        assertEquals(2f / 3f, PanelTokens.scale(320f, 1f), 0.001f)
        assertTrue("a broken density never collapses the card", PanelTokens.scale(1200f, 0f) > 0f)
    }

    private fun live(frontendConnected: Boolean) = RendererAdmissionRuntime.Live(1L, null, frontendConnected, null)
}
