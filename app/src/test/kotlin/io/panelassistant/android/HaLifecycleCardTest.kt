package io.panelassistant.android

import io.panelassistant.android.sensors.HaLifecycle
import io.panelassistant.android.sensors.HaLifecycleNotice
import io.panelassistant.android.sensors.HaLifecyclePhase
import io.panelassistant.android.sensors.HaLifecycleReason
import io.panelassistant.android.sensors.HaLifecycleState
import io.panelassistant.android.testsupport.Node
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
    private val restart = DashboardRestart(1, "20000,60000,20000")

    private fun HaLifecycle.notice(phase: HaLifecyclePhase, nowMs: Long, elapsedMs: Long? = 0L, expectedMs: Long? = 100_000L) =
        onNativeNotice(HaLifecycleNotice(phase, HaLifecycleReason.RESTART, elapsedMs, expectedMs), nowMs)

    private fun cardAt(tracker: HaLifecycle, nowMs: Long, dashboardConnected: Boolean = false): HaLifecycleCard? {
        val snap = tracker.snapshot(nowMs)
        val state = haLifecycleNoticeState(snap, live(dashboardConnected)) ?: return null
        restart.observe(snap, dashboardConnected)
        return haLifecycleCard(state, snap, dashboardConnected, restart = restart)
    }

    @Test fun aMeasuredRestartCountsDownWhileStoppingFillsTheFirstStep() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        val card = cardAt(tracker, 15_000L)!!
        assertEquals(HaRestartStep.STOPPING, card.step)
        assertEquals(85_000L, card.remainingMs)
        assertEquals(100_000L, card.usualMs)
        // Three quarters of this panel’s usual 20 seconds to first response.
        assertEquals(listOf(max * 3 / 4, 0, 0), card.fills)
    }

    @Test fun activeStepAdvancesFromItsOwnStartAndCannotFillTheNextStep() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 20_000L, elapsedMs = 20_000L)
        }
        assertEquals(listOf(max, max, 0), cardAt(tracker, 90_000L)!!.fills)
        assertEquals(listOf(max, max, 0), cardAt(tracker, 90_000L, true)!!.fills)
        assertEquals(listOf(max, max, max / 4), cardAt(tracker, 95_000L, true)!!.fills)
    }

    @Test fun usableStopsTheClockAndTeachesOnlyTheDashboardTime() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L, expectedMs = 355_000) }
        val first = DashboardRestart(1, "")
        fun observe(at: Long, connected: Boolean): HaLifecycleCard {
            val snap = tracker.snapshot(at)
            first.observe(snap, connected)
            return haLifecycleCard(snap.state, snap, connected, restart = first)
        }
        assertNull(observe(1, true).usualMs)
        assertEquals(HaRestartStep.STOPPING, observe(2, true).step)
        observe(1000, false)
        assertEquals(HaRestartStep.RELOADING, observe(20_000, true).step)
        val starting = HaLifecycleNotice(HaLifecyclePhase.STARTING, HaLifecycleReason.RESTART, 22_000, 355_000, listOf("Vacuum"))
        tracker.onNativeNotice(starting, 22_000)
        val saved = mutableListOf<String>()
        first.check(tracker.snapshot(22_000), { it(false) }, { 0L }, saved::add)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(observe(22_000, true)))
        var stale: ((Boolean) -> Unit)? = null
        first.check(tracker.snapshot(23_000), { stale = it }, { 0L }, saved::add)
        observe(24_000, false)
        observe(25_000, true)
        stale!!(true)
        assertTrue(saved.isEmpty())
        first.check(tracker.snapshot(27_000), { it(true) }, { 0L }, saved::add)
        val usable = observe(320_000, true)
        assertEquals(R.string.ha_dashboard_ready, haLifecycleDetail(usable))
        assertEquals(listOf("Vacuum"), usable.startingIntegrations)
        assertNull(usable.overdueMs)
        assertEquals(listOf(max, max, max), usable.fills)
        first.check(tracker.snapshot(320_000), { it(true) }, { 0L }, saved::add)
        assertEquals("20000,0,7000", saved.single())
        val next = DashboardRestart(2, saved.single())
        assertEquals(27_000L, haLifecycleCard(HaLifecycleState.SHUTTING_DOWN, tracker.snapshot(1), restart = next).usualMs)
    }

    @Test fun aLastUpdateDuringShutdownIsStillCachedOnReconnect() {
        Node.assumeAvailable()
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 1, true)
        val initial = restart.probe()
        val captures = mutableListOf<String>()
        restart.observe(tracker.snapshot(100), false, captures::add)
        restart.observe(tracker.snapshot(150), false, captures::add)
        val drop = captures.single()
        cardAt(tracker, 200, true)
        val probe = restart.probe()
        val later = DashboardRestart(1, "")
        later.observe(tracker.snapshot(100), false)
        later.observe(tracker.snapshot(200), true)
        later.observe(tracker.snapshot(300), false, captures::add)
        val secondDrop = captures[1]
        val next = later.probe()
        val (code, output) = Node.run(stdin = """
            const sensor = {state:'12', last_updated:'A'};
            const root = {hass:{connected:true, states:{'sensor.temperature':sensor}}, _curView:0,
                lovelace:{config:{views:[{entity:'sensor.temperature'}]}}};
            const document = {querySelector: key => key === 'hui-root' ? root : {shadowRoot:document}};
            $initial;
            sensor.last_updated = 'B'; // Last update on the old socket.
            root.hass.connected = false;
            $drop;
            root.hass.connected = true;
            console.log($probe);
            sensor.last_updated = 'C';
            console.log($probe);
            const assert = require('node:assert/strict');
            // A second drop missed the page entirely. The first probe must seed again.
            assert.equal($next, false);
            // Or native loss arrived before the old page saw its socket close.
            $secondDrop;
            sensor.last_updated = 'D';
            assert.equal($next, false);
            sensor.last_updated = 'E';
            assert.equal($next, true);
        """.trimIndent())
        assertEquals(output, 0, code)
        val (cached, fresh) = output.trim().lines().map { it.toBooleanStrict() }
        val saved = mutableListOf<String>()
        restart.check(tracker.snapshot(200), { it(cached) }, { 200L }, saved::add)
        assertEquals(false, cardAt(tracker, 200, true)!!.usable)
        assertTrue(saved.isEmpty())
        restart.check(tracker.snapshot(300), { it(fresh) }, { 300L }, saved::add)
        assertTrue(cardAt(tracker, 300, true)!!.usable)
        assertEquals("20000,60000,20000;200,0,100", saved.single())
    }

    @Test fun aMissingEntityBaselineCannotDeclareReadyOrTeachAFalseTime() {
        Node.assumeAvailable()
        val (code, output) = Node.run(stdin = """
            const room = {state:'on', last_updated:'old'};
            const study = {state:'off', last_updated:'old'};
            const states = {'light.room':room, 'light.study':study};
            let root = {hass:{connected:true, states}, _curView:0,
                lovelace:{config:{views:[{entity:'light.room'}, {entities:['light.study']}]}}};
            const document = {querySelector: key => key === 'hui-root' ? root : {shadowRoot:document}};
            const arm = () => ${restart.probe(arm = true)};
            const probe = () => ${restart.probe()};
            console.log(probe()); // No shutdown on this page.
            arm();
            console.log(probe());
            root._curView = 1;
            console.log(probe());
            study.last_updated = 'new';
            root.lovelace.config.views[1].entities.push('light.desk');
            states['light.desk'] = {state:'on', last_updated:'old'};
            console.log(probe()); // The desk first appeared after arming.
            root = {hass:root.hass, lovelace:root.lovelace, _curView:1};
            console.log(probe()); // A reload lost all earlier observations.
            study.last_updated = 'newer';
            console.log(probe()); // Only one of two refreshed.
            states['light.desk'] = {state:'unavailable', last_updated:'new'};
            console.log(probe());
            states['light.desk'] = {state:'off', last_updated:'newer'};
            console.log(probe());
            const nextEpisode = () => ${DashboardRestart(2, "").probe()};
            require('node:assert/strict').equal(nextEpisode(), false);
        """.trimIndent())
        assertEquals(output, 0, code)
        val results = output.trim().lines().map { it.toBooleanStrict() }
        assertEquals(List(7) { false } + true, results)

        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 1, false)
        val saved = mutableListOf<String>()
        for ((i, fresh) in results.withIndex()) {
            val at = 1000L + i * 1000L
            cardAt(tracker, at, true)
            restart.check(tracker.snapshot(at), { it(fresh) }, { at }, saved::add)
            assertEquals(i == results.lastIndex, cardAt(tracker, at, true)!!.usable)
            assertEquals(i == results.lastIndex, saved.isNotEmpty())
        }
        assertEquals("20000,60000,20000;1000,0,7000", saved.single())
    }

    @Test fun nativeAuthWithAnOldConnectedPageStillNeedsAFreshRendererConnection() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.SHUTTING_DOWN, 0L) }
        cardAt(tracker, 0L, true)
        tracker.onSocketAuthenticated(10_000)
        assertEquals(HaRestartStep.STARTING, cardAt(tracker, 11_000L, true)!!.step)
        cardAt(tracker, 12_000L, false)
        assertEquals(HaRestartStep.RELOADING, cardAt(tracker, 13_000L, true)!!.step)
    }

    @Test fun anUnmeasuredStartupCanBecomeUsableWithoutTeachingAPartialSample() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, null) }
        assertEquals(HaRestartStep.RELOADING, cardAt(tracker, 10_000, true)!!.step)
        restart.check(tracker.snapshot(10_000), { it(true) }, { 10_000L }) { error("no shutdown stamp") }
        assertTrue(cardAt(tracker, 11_000, true)!!.usable)
    }

    @Test fun phaseMediansRejectAnOutlierAndMalformedHistory() {
        val measured = DashboardRestart(1, "bad;5000,2000,1000;1000,1000,9000;3000,300000,3000;1,2,-1")
        assertEquals(listOf(3000L, 2000L, 3000L), measured.durations)
    }

    @Test fun reloadingAheadOfTheUsualTimeFillsTheStepsBehindAndStopsCountingDown() {
        // Maintainer, 2026-12-18: the pill jumped to Reloading while the bar stayed in Starting and the
        // countdown kept running, with the dashboard visibly redrawing.
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        val starting = cardAt(tracker, 50_000L, dashboardConnected = false)!!
        assertEquals(listOf(max, max * 2 / 3, 0), starting.fills)
        assertEquals(50_000L, starting.remainingMs)
        assertEquals(R.string.ha_until_dashboard, haLifecycleDetail(starting))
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
        assertEquals(listOf(max, max, max), previous.fills)
    }

    @Test fun startingAheadOfTheTimelineFillsStopping() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 10_000L, elapsedMs = 10_000L)
        }
        // Home Assistant is starting at a fifth of the usual time, so stopping is done.
        val card = cardAt(tracker, 20_000L)!!
        assertEquals(listOf(max, max / 6, 0), card.fills)
        assertEquals("starting still counts down to the usual time", 80_000L, card.remainingMs)
    }

    @Test fun reloadingBehindTheUsualTimeKeepsTheTimelineAndShowsTheStep() {
        val tracker = HaLifecycle().apply {
            notice(HaLifecyclePhase.SHUTTING_DOWN, 0L)
            notice(HaLifecyclePhase.STARTING, 40_000L, elapsedMs = 40_000L)
        }
        cardAt(tracker, 76_000L, true)
        val card = cardAt(tracker, 90_000L, dashboardConnected = true)!!
        assertEquals(listOf(max, max, max * 7 / 10), card.fills)
        assertNull(card.remainingMs)
        assertEquals(R.string.ha_reloading_detail, haLifecycleDetail(card))
    }

    @Test fun anOverdueRestartSitsFullAndCountsUpWithoutRunningBackwards() {
        val tracker = HaLifecycle().apply { notice(HaLifecyclePhase.STARTING, 0L, elapsedMs = 0L, expectedMs = 30_000L) }
        val card = cardAt(tracker, 124_000L)!!
        assertEquals("the usual time is used up; the step name and pill say where it is", listOf(max, max, max), card.fills)
        assertEquals(HaRestartStep.STARTING, card.step)
        assertNull(card.remainingMs)
        assertEquals(24_000L, card.overdueMs)
        assertEquals("+0:24", "+" + haLifecycleClock(card.overdueMs!!))
        assertEquals(R.string.ha_past_usual, haLifecycleDetail(card))
        val reloading = cardAt(tracker, 124_000L, dashboardConnected = true)!!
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
        val reloading = haLifecycleCard(HaLifecycleState.STARTING, tracker.snapshot(20_000L), true)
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
        cardAt(tracker, 72_000L, true)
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
