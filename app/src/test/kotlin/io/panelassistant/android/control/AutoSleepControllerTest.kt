package io.panelassistant.android.control

import io.panelassistant.android.DashboardRendererRig
import io.panelassistant.android.ServiceDisplay
import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.sensors.HaPresenceActivityMarker
import io.panelassistant.android.sensors.HaPresenceAggregate
import io.panelassistant.android.sensors.HaPresencePhase
import io.panelassistant.android.sensors.HaPresenceRequest
import io.panelassistant.android.sensors.HaPresenceSelectedHistory
import io.panelassistant.android.sensors.HaPresenceTransition
import io.panelassistant.android.sensors.HaPresenceValue
import io.panelassistant.android.sensors.HaRoomLightSnapshot
import io.panelassistant.android.sensors.ProximityCalibrationEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
class AutoSleepControllerTest {
    @Test fun `restored learning survives a newer panel configuration refresh`() = runTest {
        val h = virtualHarness(source = "panel")
        try {
            h.start()
            assertTrue(h.controller.noteProximityState(false))
            h.await { h.status().getBoolean("available") }
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS, h.status().getLong("learned_lease_ms"))
            h.learning.restoredLeaseMs = 25L * MINUTE

            repeat(2) {
                assertTrue(h.controller.adoptRestoredRecord())
                assertTrue(h.controller.refresh())
                h.settle()
                assertEquals(25L * MINUTE, h.status().getLong("learned_lease_ms"))
            }
        } finally { h.closeWithVirtualTime(::runCurrent) }
        assertFalse(h.controller.adoptRestoredRecord())
    }

    @Test fun `restored learning is used by the refreshed Home Assistant source set`() = runTest {
        val h = virtualHarness()
        try {
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS, h.status().getLong("learned_lease_ms"))
            h.learning.restoredLeaseMs = 25L * MINUTE

            assertTrue(h.controller.adoptRestoredRecord())
            h.settle()
            assertEquals(2, h.requests.size)
            val refreshed = h.requests.last()
            h.offer(aggregate(refreshed, 1L, HaPresenceValue.OFF))
            h.settle()
            assertEquals(25L * MINUTE, h.status().getLong("learned_lease_ms"))
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `owner touch delay powers screen fully off without presence or HA`() = runTest {
        val h = virtualHarness(source = "touch")
        try {
            assertFalse(h.start().enabled)
            h.await { h.status().getBoolean("available") }
            assertEquals("30s", h.controller.activitySnapshot().learnedDelay)
            h.now.set(29_000L)
            val firstToken = h.controller.deadlineTokenForTest()
            h.controller.advanceToForTest(h.now.get())
            h.await { h.controller.deadlineTokenForTest() > firstToken }
            assertFalse(h.status().toString(), h.screen.isIntendedOff())

            h.controller.noteTouchForTest(29_000L, null)
            h.await { h.status().getString("reason") == "touch_activity" }
            h.now.set(58_999L)
            val secondToken = h.controller.deadlineTokenForTest()
            h.controller.advanceToForTest(h.now.get())
            h.await { h.controller.deadlineTokenForTest() > secondToken }
            assertFalse(h.status().toString(), h.screen.isIntendedOff())
            h.now.set(59_000L)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.routeSelection().selected == ScreenOff.DAEMON_BLPOWER }
            assertTrue(h.screen.isIntendedOff())
            assertEquals(ScreenOff.DAEMON_BLPOWER, h.screen.routeSelection().selected)
            h.now.set(60_000L)
            h.wakeTap.fireTap()
            h.await { !h.screen.isIntendedOff() && h.status().getString("reason") == "touch_activity" }
            h.now.set(90_000L)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.isIntendedOff() }
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `an expired touch delay takes effect when the last visible hold ends`() = runTest {
        val h = virtualHarness(source = "touch")
        try {
            h.start()
            h.await { h.status().getBoolean("available") }
            val identify = Any()
            val setup = Any()
            assertTrue(h.screen.acquireVisibleHold(identify))
            assertTrue(h.screen.acquireVisibleHold(setup))
            h.now.set(31_000L)
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            assertFalse("Identify still showing", h.screen.isIntendedOff())
            h.screen.releaseVisibleHold(identify)
            h.settle()
            assertFalse("setup still showing", h.screen.isIntendedOff())
            h.screen.releaseVisibleHold(setup)
            h.settle()
            assertTrue("no further touch is needed", h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a touch during Identify keeps its full delay after release`() = runTest {
        val h = virtualHarness(source = "touch")
        try {
            h.start()
            h.await { h.status().getBoolean("available") }
            val identify = Any()
            assertTrue(h.screen.acquireVisibleHold(identify))
            h.now.set(31_000L)
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            h.controller.noteTouchForTest(h.now.get(), null)
            h.screen.releaseVisibleHold(identify)
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            h.now.set(61_000L)
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `owner change to touch delay replaces the running deadline`() = runTest {
        val h = virtualHarness(source = "touch")
        try {
            h.start()
            h.await { h.status().getBoolean("available") }
            h.now.set(10_000L)
            h.setTouchDelaySeconds(45)
            h.await { h.status().getLong("learned_lease_ms") == 45_000L }
            h.now.set(39_999L)
            val firstToken = h.controller.deadlineTokenForTest()
            h.controller.advanceToForTest(h.now.get())
            h.await { h.controller.deadlineTokenForTest() > firstToken }
            assertFalse(h.screen.isIntendedOff())
            h.now.set(54_999L)
            val secondToken = h.controller.deadlineTokenForTest()
            h.controller.advanceToForTest(h.now.get())
            h.await { h.controller.deadlineTokenForTest() > secondToken }
            assertFalse(h.screen.isIntendedOff())
            h.now.set(55_000L)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.routeSelection().selected == ScreenOff.DAEMON_BLPOWER }
            val generation = h.screen.currentOffGeneration()
            h.setTouchDelaySeconds(60)
            h.await { h.status().getLong("learned_lease_ms") == 60_000L }
            assertEquals(generation, h.screen.currentOffGeneration())
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `an inherited dark screen in touch mode stays dark when a room light is already on`() = runTest {
        val h = virtualHarness(source = "touch", inheritedDark = true, roomLights = true)
        try {
            h.start()
            h.settle()
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            h.now.set(1_000L)
            h.lit(edges = 0)
            assertTrue("initial lit room light after restart must not wake inherited dark screen", h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            h.now.set(2_000L)
            h.dark(edges = 0)
            assertTrue("room light turning off while dark must not wake", h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            h.now.set(3_000L)
            h.lit(edges = 1)
            assertFalse("fresh light off-to-on edge still wakes the screen", h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `changing the touch delay while dark does not start a countdown or wake on room light updates`() = runTest {
        val h = virtualHarness(source = "touch", roomLights = true)
        try {
            ready(h, PresenceModeSources.TOUCH)
            h.at(30_000L)
            assertTrue(h.screen.isIntendedOff())

            h.now.set(31_000L)
            h.setTouchDelaySeconds(120)
            h.settle()
            assertTrue(h.screen.isIntendedOff())

            h.now.set(32_000L)
            h.lit(edges = 0)
            assertTrue("hydrated lit light after touch delay change while dark must not wake", h.screen.isIntendedOff())

            h.now.set(33_000L)
            h.dark(edges = 0)
            assertTrue("light turning off after touch delay change while dark must not wake", h.screen.isIntendedOff())

            h.now.set(40_000L)
            h.wakeTap.fireTap()
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            h.at(40_000L + 119_999L)
            assertFalse(h.screen.isIntendedOff())
            h.at(40_000L + 120_000L)
            assertTrue("waking after delay change sleeps at the new delay", h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `switching to touch mode after a refused off keeps the touch delay once the screen wakes`() = runTest {
        val h = virtualHarness(source = "panel", wakeTapAvailable = false, roomLights = true)
        try {
            ready(h, PresenceModeSources.PANEL)
            h.dark(edges = 0)
            assertEquals(SleepOutcome.REFUSED, h.screen.sleep())
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.screen.isConfirmedDark())

            h.sourceSetting.set("touch")
            h.controller.refresh()
            h.settle()

            h.lit(edges = 1)
            assertFalse(h.screen.isIntendedOff())
            h.wakeTap.canArm = true
            h.dark(edges = 1)
            assertFalse("refused off left the screen lit so the touch delay still holds", h.screen.isIntendedOff())
            h.at(29_999L)
            assertFalse(h.screen.isIntendedOff())
            h.at(30_000L)
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `unrelated refresh neither postpones touch expiry nor wakes an off screen`() = runTest {
        val h = virtualHarness(source = "touch")
        try {
            h.start()
            h.await { h.status().getBoolean("available") }
            h.now.set(10_000L)
            h.controller.refresh()
            h.await { h.requests.size == 2 }
            h.now.set(30_000L)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.routeSelection().selected == ScreenOff.DAEMON_BLPOWER }
            val generation = h.screen.currentOffGeneration()
            h.now.set(31_000L)
            h.controller.refresh()
            h.await { h.requests.size == 3 }
            assertEquals(generation, h.screen.currentOffGeneration())
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `panel source restores touch correction after controller restart`() {
        val learning = FakeLearning(persistCorrections = true)
        Harness(source = "panel", learning = learning).use { h ->
            h.start()
            h.controller.noteProximityState(false)
            h.await { h.status().getBoolean("available") }
            h.now.set(MIN_AUTO_SLEEP_LEASE_MS)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screenChanges.contains(false) }
            h.now.addAndGet(MINUTE)
            h.wakeTap.fireTap()
            h.await { learning.corrections.size == 1 }
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS + PREMATURE_TOUCH_CORRECTION_MS, learning.corrections.single())
        }
        Harness(source = "panel", learning = learning).use { h ->
            h.start()
            h.controller.noteProximityState(false)
            h.await { h.status().getBoolean("available") }
            assertEquals(learning.corrections.single(), h.status().getLong("learned_lease_ms"))
            h.now.set(MIN_AUTO_SLEEP_LEASE_MS)
            h.controller.advanceToForTest(h.now.get())
            h.controller.noteProximityState(false)
            h.await { h.controller.feedPositionForTest()?.revision == 3L }
            assertFalse(h.screen.isIntendedOff())
            h.now.set(learning.corrections.single())
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.isIntendedOff() }
        }
    }

    /**
     * Invariant: opening Auto sleep under a wrong wall date never deletes a learned day only because it is ahead
     * of that date, the lease counts only the retained week up to today, and a day added under the wrong date
     * cannot push a learned day out of storage. Seven-day retention still applies.
     *
     * Each row opens the real controller with panel presence over the real learning store, as a service start
     * does, at the given wall dates in turn; only the store's wall clock is injected. The lease is the one the
     * controller reports and sleeps by.
     */
    @Test fun `a wrong wall date at panel presence startup keeps the learned sleep lease`() {
        val learned = 22L * MINUTE
        data class Row(val name: String, val seed: (AutoSleepLearningStore, AtomicLong) -> Unit, val opens: List<Long>, val expected: Long)
        fun twentyMinuteGaps(days: List<Long>) = { store: AutoSleepLearningStore, wall: AtomicLong ->
            days.forEach { day -> wall.set(TODAY + day * DAY); repeat(3) { store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, 20L * MINUTE) } }
        }
        val rows = listOf(
            Row("starts on an old date", twentyMinuteGaps(listOf(-1L, 0L)), listOf(TODAY - 30L * DAY, TODAY), learned),
            Row("steps back two days", twentyMinuteGaps(listOf(-1L, 0L)), listOf(TODAY - 2L * DAY, TODAY), learned),
            Row("starts on an old date and learns a gap there", { store, wall ->
                (-6L..-1L).forEach { day -> wall.set(TODAY + day * DAY); store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE) }
                twentyMinuteGaps(listOf(0L))(store, wall)
                wall.set(TODAY - 30L * DAY)
                store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE)
            }, listOf(TODAY), learned),
            Row("a fast clock learned longer gaps, then is corrected", { store, wall ->
                twentyMinuteGaps(listOf(-1L, 0L))(store, wall)
                wall.set(TODAY + 3L * DAY)
                repeat(3) { store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, 28L * MINUTE) }
            }, listOf(TODAY), learned),
            Row("two learned weeks are stored, then a gap is learned 30 days behind", { store, wall ->
                // Written from the newest down, each write's clock is behind the days already kept.
                wall.set(TODAY)
                repeat(3) { store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, 20L * MINUTE) }
                (-1L downTo -13L).forEach { day -> wall.set(TODAY + day * DAY); store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE) }
                wall.set(TODAY - 30L * DAY)
                store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE)
            }, listOf(TODAY), learned),
            Row("storage is full of days ahead of the clock, then a gap is learned today", { store, wall ->
                // Written from the farthest down, each write's clock is behind the days already kept.
                (22L downTo 1L).forEach { day -> wall.set(TODAY + day * DAY); store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE) }
                wall.set(TODAY - 6L * DAY)
                repeat(3) { store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, 20L * MINUTE) }
                (-5L..-1L).forEach { day -> wall.set(TODAY + day * DAY); store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE) }
                wall.set(TODAY)
                store.recordGap(PANEL_PARTITION, AutoSleepLocalEvidence.PROXIMITY, MINUTE)
            }, listOf(TODAY), learned),
            Row("control: a week-old schedule expires", twentyMinuteGaps(listOf(-10L)), listOf(TODAY), MIN_AUTO_SLEEP_LEASE_MS),
        )
        val leases = rows.map { row ->
            val preferences = io.panelassistant.android.fakePreferences().instance
            val wall = AtomicLong()
            row.seed(AutoSleepLearningStore(preferences, wall::get, Unit, minimumWriteIntervalMs = 0L), wall)
            row.name to row.opens.map { at ->
                // A fresh store per opening: a new process reads only what the previous one persisted.
                val store = AutoSleepLearningStore(preferences, { at }, Unit, minimumWriteIntervalMs = 0L)
                Harness(source = "panel", learning = FakeLearning(store = store)).use { h ->
                    h.start()
                    h.controller.noteProximityState(false)
                    h.await { h.status().getBoolean("available") }
                    h.status().getLong("learned_lease_ms")
                }
            }.last()
        }
        assertEquals(rows.map { it.name to it.expected }, leases)
    }

    @Test fun `twenty count panel presence holds occupied and powers off at reported clear lease`() = runTest {
        val h = Harness(this, StandardTestDispatcher(testScheduler), source = "panel",
            drive = { runCurrent() }, trackBacklightPower = true)
        val calibration = ProximityCalibrationEngine.Calibration(
            mode = ProximityCalibrationEngine.Mode.RANGED, clearRaw = 220f, nearRaw = 240f,
        )
        val detector = ProximityCalibrationEngine(calibration)
        fun report(result: ProximityCalibrationEngine.Result): ProximityCalibrationEngine.Result {
            assertTrue(h.controller.noteProximityState(result.near.takeIf { result.presenceReady }))
            h.settle()
            return result
        }
        fun sample(raw: Float, atMs: Long): ProximityCalibrationEngine.Result {
            h.now.set(atMs)
            return report(detector.observe(raw, atMs))
        }
        fun settlePresence(raw: Float, near: Boolean): ProximityCalibrationEngine.Result {
            var result = sample(raw, h.now.get())
            repeat(32) {
                if (result.presenceReady && result.near == near) return result
                result = sample(raw, h.now.get() + 250L)
            }
            assertEquals("fresh samples must establish presence", near, result.near)
            return result
        }
        try {
            assertFalse(h.start().enabled)
            val initialClear = settlePresence(220f, false)
            assertEquals(false, initialClear.near)
            assertEquals(0, initialClear.level)
            assertTrue(h.status().getBoolean("available"))
            val leaseMs = h.status().getLong("learned_lease_ms")
            assertTrue(leaseMs > 0L)

            val occupied = settlePresence(240f, true)
            assertEquals(true, occupied.near)
            assertEquals(100, occupied.level)
            h.await { h.status().getString("reason") == "source_active" }
            assertEquals("panel", h.status().getString("source"))

            repeat((2 * leaseMs / 250L).toInt()) {
                assertEquals(true, sample(240f, h.now.get() + 250L).near)
            }
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())

            val cleared = settlePresence(220f, false)
            val clearAtMs = h.now.get()
            assertEquals(false, cleared.near)
            assertEquals(0, cleared.level)
            h.await { h.status().getString("reason") == "source_activity_lease" }
            assertEquals(leaseMs, h.status().getLong("learned_lease_ms"))

            sample(220f, clearAtMs + leaseMs / 2L)
            sample(220f, clearAtMs + leaseMs - 1L)
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())

            h.now.set(clearAtMs + leaseMs)
            h.controller.advanceToForTest(h.now.get())
            h.settle()
            assertEquals(ScreenOff.DAEMON_BLPOWER, h.screen.routeSelection().selected)
            assertTrue(h.screen.isIntendedOff())
            assertFalse("the reported expiry must power the panel off", h.backlightPowered())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `panel presence cannot wake dark screen but source loss restores owned sleep`() {
        Harness(source = "panel").use { h ->
            h.start()
            h.controller.noteProximityState(false)
            h.await { h.status().getBoolean("available") }
            h.now.set(MIN_AUTO_SLEEP_LEASE_MS)
            h.controller.advanceToForTest(h.now.get())
            h.await { h.screen.isIntendedOff() }
            h.controller.noteProximityState(true)
            h.await { h.status().getString("reason") == "source_active" }
            assertTrue(h.screen.isIntendedOff())
            h.controller.noteProximityState(null)
            h.await { !h.screen.isIntendedOff() }
            assertFalse(h.status().getBoolean("available"))
            assertEquals("source_unavailable", h.status().getString("phase"))
        }
    }

    @Test fun `panel source loss preserves a manually dark screen`() {
        Harness(source = "panel").use { h ->
            h.start()
            h.controller.noteProximityState(true)
            h.await { h.status().getBoolean("available") }
            h.screen.sleep()
            assertTrue(h.screen.isIntendedOff())
            h.controller.noteProximityState(null)
            h.await { h.status().getString("phase") == "source_unavailable" }
            assertTrue(h.screen.isIntendedOff())
        }
    }

    @Test fun `panel source ignores HA aggregates and never requests HA history`() {
        Harness(source = "panel", history = { _, _ -> error("must not read HA") }).use { h ->
            val request = h.start()
            h.controller.noteProximityState(null)
            h.offer(aggregate(request, 99L, HaPresenceValue.ON))
            h.await { h.status().getString("phase") == "source_unavailable" }
            assertFalse(h.status().getBoolean("available"))
            val history = JSONObject(runBlocking { h.controller.historyJson(6) })
            assertEquals("panel_proximity", history.getString("source_scope"))
            assertEquals("local_history_unavailable", history.getString("detail"))
        }
    }

    @Test fun `history uses one hour warmup current lease and selected Area sources`() {
        val requested = CopyOnWriteArrayList<Pair<Long, Long>>()
        Harness(history = { start, end ->
            requested += start to end
            HaPresenceSelectedHistory(
                setOf(SOURCE), start, end,
                mapOf(SOURCE to listOf(
                    HaPresenceTransition(SOURCE, start, HaPresenceValue.OFF),
                    HaPresenceTransition(SOURCE, start + MINUTE, HaPresenceValue.ON),
                    HaPresenceTransition(SOURCE, start + 2 * MINUTE, HaPresenceValue.OFF),
                )),
                mapOf(SOURCE to "Kitchen motion"),
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            val json = JSONObject(runBlocking { h.controller.historyJson(6) })

            assertTrue(json.getBoolean("available"))
            assertEquals(2 * 60 * MINUTE, json.getLong("window_start_epoch_ms"))
            assertEquals(8 * 60 * MINUTE, json.getLong("window_end_epoch_ms"))
            assertEquals(60 * MINUTE, json.getLong("warmup_ms"))
            assertEquals(MINUTE, json.getLong("bucket_ms"))
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS, json.getLong("learned_lease_ms"))
            assertEquals(listOf(60 * MINUTE to 8 * 60 * MINUTE), requested)
            assertEquals(1, json.getInt("source_count"))
            assertFalse(json.has("sources"))
            assertTrue(json.getJSONArray("segments").length() > 0)
            assertTrue(json.getJSONArray("segments").length() <= 360)
            val lane = json.getJSONArray("source_lanes").getJSONObject(0)
            assertEquals("Kitchen motion", lane.getString("label"))
            assertTrue(lane.getJSONArray("segments").length() > 0)
            assertEquals(3, json.getJSONObject("diagnostics").getInt("history_rows"))
        }
    }

    @Test fun `identical concurrent history requests share one HA read`() {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val calls = AtomicLong()
        Harness(history = { start, end ->
            calls.incrementAndGet()
            entered.complete(Unit)
            release.await()
            HaPresenceSelectedHistory(
                setOf(SOURCE), start, end,
                mapOf(SOURCE to listOf(HaPresenceTransition(SOURCE, start, HaPresenceValue.OFF))),
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            runBlocking {
                val first = async(start = CoroutineStart.UNDISPATCHED) { h.controller.historyJson(6) }
                entered.await()
                val second = async(start = CoroutineStart.UNDISPATCHED) { h.controller.historyJson(6) }
                assertEquals(1L, calls.get())
                release.complete(Unit)
                assertEquals(first.await(), second.await())
            }
            assertEquals(1L, calls.get())
        }
    }

    @Test fun `new projection revision cannot join an older same-hours history flight`() {
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val calls = AtomicLong()
        Harness(history = { start, end ->
            val call = calls.incrementAndGet()
            if (call == 1L) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            HaPresenceSelectedHistory(
                setOf(SOURCE), start, end,
                mapOf(SOURCE to listOf(HaPresenceTransition(SOURCE, start, HaPresenceValue.OFF))),
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            runBlocking {
                val first = async(start = CoroutineStart.UNDISPATCHED) { h.controller.historyJson(6) }
                firstEntered.await()
                h.offer(aggregate(
                    request,
                    1L,
                    HaPresenceValue.ON,
                    marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get()),
                ))
                h.await { h.status().getString("reason") == "source_active" }
                val second = async(start = CoroutineStart.UNDISPATCHED) { h.controller.historyJson(6) }
                assertEquals(1L, calls.get())
                releaseFirst.complete(Unit)
                first.await()
                second.await()
            }
            assertEquals(2L, calls.get())
        }
    }

    @Test fun `history transport failure returns an unavailable projection`() {
        Harness(history = { _, _ -> error("offline") }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            val json = JSONObject(runBlocking { h.controller.historyJson(6) })

            assertFalse(json.getBoolean("available"))
            assertEquals("history_unavailable", json.getString("detail"))
            assertEquals(0, json.getJSONArray("segments").length())
            assertEquals(0, json.getJSONArray("source_lanes").length())
        }
    }

    @Test fun `typed history failure detail survives the replay projection`() {
        Harness(history = { _, _ -> error("history_transport") }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            val json = JSONObject(runBlocking { h.controller.historyJson(6) })

            assertFalse(json.getBoolean("available"))
            assertEquals("history_transport", json.getString("detail"))
        }
    }

    @Test fun `history keeps every selected source and disambiguates duplicate labels`() {
        val ids = (1..40).mapTo(linkedSetOf()) { "binary_sensor.motion_$it" }
        Harness(history = { start, end ->
            HaPresenceSelectedHistory(
                ids, start, end,
                ids.associateWith { id -> listOf(HaPresenceTransition(id, start, HaPresenceValue.OFF)) },
                ids.associateWith { id -> if (id == "binary_sensor.motion_1") id else "Motion" },
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF, sources = ids))
            h.await { h.status().getString("phase") == "live" }

            val lanes = JSONObject(runBlocking { h.controller.historyJson(1) }).getJSONArray("source_lanes")

            assertEquals(40, lanes.length())
            assertEquals("Activity source", lanes.getJSONObject(0).getString("label"))
            assertEquals("Motion", lanes.getJSONObject(1).getString("label"))
            assertEquals("Motion (2)", lanes.getJSONObject(2).getString("label"))
        }
    }

    @Test fun `history buckets a well provisioned source set instead of rejecting its count`() {
        val ids = (1..300).mapTo(linkedSetOf()) { "binary_sensor.motion_$it" }
        Harness(history = { start, end ->
            HaPresenceSelectedHistory(
                ids, start, end,
                ids.associateWith { id -> listOf(HaPresenceTransition(id, start, HaPresenceValue.OFF)) },
                ids.associateWith { "Motion" },
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF, sources = ids))
            h.await { h.status().getString("phase") == "live" }

            val json = JSONObject(runBlocking { h.controller.historyJson(48) })

            assertTrue(json.getBoolean("available"))
            assertEquals(300, json.getJSONArray("source_lanes").length())
            assertTrue(json.getLong("source_bucket_ms") > MINUTE)
        }
    }

    @Test fun `suppressed history lane remains visible but cannot affect replay`() {
        val excluded = "binary_sensor.excluded"
        Harness(history = { start, end ->
            HaPresenceSelectedHistory(
                sourceIds = setOf(SOURCE),
                startEpochMs = start,
                endEpochMs = end,
                transitions = mapOf(
                    SOURCE to listOf(HaPresenceTransition(SOURCE, start, HaPresenceValue.OFF)),
                    excluded to listOf(HaPresenceTransition(excluded, start, HaPresenceValue.ON)),
                ),
                sourceLabels = mapOf(SOURCE to "Included", excluded to "Suppressed"),
                discoveredSourceIds = setOf(SOURCE, excluded),
                excludedSourceIds = setOf(excluded),
                areaName = "Office",
                areaKey = "a".repeat(64),
                sourceKeys = mapOf(SOURCE to "b".repeat(64), excluded to "c".repeat(64)),
            )
        }).use { h ->
            h.wallNow.set(8 * 60 * MINUTE)
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }

            val raw = runBlocking { h.controller.historyJson(6) }
            val json = JSONObject(raw)
            assertEquals("Office", json.getString("area_name"))
            assertEquals(1, json.getInt("source_count"))
            assertEquals(2, json.getInt("discovered_source_count"))
            val lanes = json.getJSONArray("source_lanes")
            assertEquals(2, lanes.length())
            val byLabel = (0 until lanes.length()).associate { index ->
                lanes.getJSONObject(index).getString("label") to lanes.getJSONObject(index)
            }
            assertTrue(byLabel.getValue("Included").getBoolean("included"))
            assertFalse(byLabel.getValue("Suppressed").getBoolean("included"))
            assertFalse(raw.contains(excluded))
            val outputs = json.getJSONArray("segments")
            assertTrue((0 until outputs.length()).none {
                outputs.getJSONObject(it).getString("output") == "hold_awake"
            })
        }
    }

    @Test fun discoveryDiagnosticSurvivesControllerAndHttpProjection() = Harness().use { h ->
        val request = h.start()
        h.offer(aggregate(
            request,
            revision = 0L,
            state = HaPresenceValue.UNAVAILABLE,
            phase = HaPresencePhase.DISCOVERY_FAILED,
            hydrated = false,
            detail = "registry_transport",
        ))

        h.await { h.status().getString("phase") == "discovery_failed" }
        assertEquals("registry_transport", h.status().getString("detail"))
    }

    @Test fun `a screen a replaced process left asleep stays asleep until presence returns`() =
        Harness(inheritedDark = true).use { h ->
            val request = h.start()
            h.await { h.screen.isIntendedOff() }
            assertFalse(h.screen.recoverUnexpectedDark())
            // The stream reports DISABLED before it subscribes; neither transit may release the adopted off.
            assertEquals(0, h.status().getInt("source_count"))
            assertTrue(h.offer(aggregate(request, 0L, HaPresenceValue.OFF,
                phase = HaPresencePhase.DISABLED, hydrated = false)))
            h.await { h.status().getInt("source_count") == 1 }
            assertTrue(h.screen.isIntendedOff())
            assertTrue(h.offer(aggregate(request, 0L, HaPresenceValue.OFF,
                phase = HaPresencePhase.CONNECTING, hydrated = false)))
            h.await { h.status().getString("phase") == "connecting" }
            assertTrue(h.screen.isIntendedOff())
            assertTrue(h.offer(aggregate(request, 1L, HaPresenceValue.OFF)))
            h.await { h.status().getString("phase") == "live" }
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            assertTrue(h.offer(aggregate(request, 2L, HaPresenceValue.ON)))
            h.await { !h.screen.isIntendedOff() }
            // The intent flips before the daemon powers the backlight, so wait for the power itself.
            h.await { h.backlightPowered() }
        }

    @Test fun `an inherited dark screen stays dark when presence starts unavailable and when it clears to nobody`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            val request = h.start()
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            assertTrue(h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE)))
            h.settle()
            assertTrue("unknown presence after restart must leave inherited dark screen dark", h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            assertTrue(h.offer(aggregate(request, 2L, HaPresenceValue.OFF)))
            h.settle()
            assertTrue("first clear reading after unknown presence must stay dark", h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())

            assertTrue(h.offer(aggregate(request, 3L, HaPresenceValue.ON)))
            h.settle()
            assertFalse("arrival still wakes the screen", h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `an inherited dark screen with unavailable presence wakes on arrival or disabling Auto-sleep`() = runTest {
        val arrival = virtualHarness(inheritedDark = true)
        try {
            val request = arrival.start()
            assertTrue(arrival.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE)))
            arrival.settle()
            assertTrue(arrival.screen.isIntendedOff())

            assertTrue(arrival.offer(aggregate(request, 2L, HaPresenceValue.ON)))
            arrival.settle()
            assertFalse(arrival.screen.isIntendedOff())
            assertTrue(arrival.backlightPowered())
        } finally { arrival.closeWithVirtualTime(::runCurrent) }

        val disabled = virtualHarness(inheritedDark = true)
        try {
            val request = disabled.start()
            assertTrue(disabled.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE)))
            disabled.settle()
            assertTrue(disabled.screen.isIntendedOff())

            disabled.setEnabled(false)
            disabled.settle()
            assertFalse(disabled.screen.isIntendedOff())
            assertTrue(disabled.backlightPowered())
        } finally { disabled.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `coalesced ON then OFF after inherited dark and unavailable presence wakes from the marker time`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            val request = h.start()
            assertTrue(h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE)))
            h.settle()
            assertTrue(h.screen.isIntendedOff())

            // ON at 1_000 ms then OFF at 2_000 ms coalesce before the actor drains; the fresh activity marker wakes.
            h.now.set(1_000L)
            val marker = HaPresenceActivityMarker(1L, SOURCE, 1_000L)
            assertTrue(h.offer(aggregate(request, 2L, HaPresenceValue.ON, marker = marker)))
            h.now.set(2_000L)
            assertTrue(h.offer(aggregate(request, 3L, HaPresenceValue.OFF, marker = marker)))
            h.settle()

            assertFalse("fresh arrival marker in coalesced ON->OFF must wake", h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())
            h.at(2_000L + MIN_AUTO_SLEEP_LEASE_MS - 1L)
            assertFalse("stays on for the lease after waking", h.screen.isIntendedOff())
            h.at(2_000L + MIN_AUTO_SLEEP_LEASE_MS)
            assertTrue("sleeps once the lease expires", h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `coalesced ON then UNAVAILABLE then OFF after inherited dark honors the fresh activity marker`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            val request = h.start()
            assertTrue(h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE)))
            h.settle()
            assertTrue(h.screen.isIntendedOff())

            // ON at 1_000 ms then UNAVAILABLE at 2_000 ms coalesce with the fresh marker, then OFF arrives at 3_000 ms.
            h.now.set(1_000L)
            val marker = HaPresenceActivityMarker(1L, SOURCE, 1_000L)
            assertTrue(h.offer(aggregate(request, 2L, HaPresenceValue.ON, marker = marker)))
            h.now.set(2_000L)
            assertTrue(h.offer(aggregate(request, 3L, HaPresenceValue.UNAVAILABLE, marker = marker)))
            h.settle()
            assertFalse("fresh arrival marker coalesced with UNAVAILABLE must wake", h.screen.isIntendedOff())
            assertTrue(h.backlightPowered())

            h.now.set(3_000L)
            assertTrue(h.offer(aggregate(request, 4L, HaPresenceValue.OFF, marker = marker)))
            h.settle()
            assertFalse("stays lit after OFF arrives with the same marker", h.screen.isIntendedOff())
            h.at(3_000L + MIN_AUTO_SLEEP_LEASE_MS - 1L)
            assertFalse(h.screen.isIntendedOff())
            h.at(3_000L + MIN_AUTO_SLEEP_LEASE_MS)
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a refresh landing after the start is dequeued still adopts the inherited dark`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            assertTrue(h.controller.start())
            // The owner has taken the start's configuration; a refresh now makes it stale before handling.
            h.controller.drainForTest { assertTrue(h.controller.refresh()) }
            h.awaitRequest(1)
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.screen.recoverUnexpectedDark())
            assertFalse(h.backlightPowered())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `an adoption refused while the touch wake is still attaching is retried before the guard`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            // Startup holds the main thread, so the first overlay attach is not confirmed in time.
            h.wakeTap.armSucceeds = false
            h.start()
            assertFalse(h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())
            h.wakeTap.armSucceeds = true
            advanceTimeBy(ADOPTION_RETRY_MS)
            runCurrent()
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.screen.recoverUnexpectedDark())
            assertFalse(h.backlightPowered())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a retried adoption after presence went live is not woken by the startup lease`() = runTest {
        val h = virtualHarness(inheritedDark = true)
        try {
            h.wakeTap.armSucceeds = false
            val request = h.start()
            // Presence reaches LIVE before the retry, so the policy already holds a fresh startup lease.
            assertTrue(h.offer(aggregate(request, 0L, HaPresenceValue.OFF)))
            h.await { h.status().getString("phase") == "live" }
            assertFalse(h.screen.isIntendedOff())
            h.wakeTap.armSucceeds = true
            advanceTimeBy(ADOPTION_RETRY_MS)
            runCurrent()
            assertTrue(h.screen.isIntendedOff())
            // The retry is a refresh, so presence resumes at the new configuration epoch.
            val resumed = h.awaitRequest(2)
            assertTrue(h.offer(aggregate(resumed, 1L, HaPresenceValue.OFF, manager = 2L)))
            h.settle()
            assertTrue(h.screen.isIntendedOff())
            assertFalse(h.backlightPowered())
            assertTrue(h.offer(aggregate(resumed, 2L, HaPresenceValue.ON, manager = 2L)))
            h.await { !h.screen.isIntendedOff() }
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `an inherited dark screen with no touch wake is left for the never-blank guard`() =
        Harness(inheritedDark = true, wakeTapAvailable = false).use { h ->
            h.start()
            assertFalse(h.screen.isIntendedOff())
            assertTrue(h.screen.recoverUnexpectedDark())
            assertTrue(h.backlightPowered())
        }

    @Test fun `with auto-sleep off an inherited dark screen stays dark for a tap`() =
        Harness(inheritedDark = true, enabled = false).use { h ->
            h.start()
            h.await { h.screen.isIntendedOff() }
            assertFalse(h.backlightPowered())
            assertFalse(h.screen.recoverUnexpectedDark())
            assertTrue(h.wakeTap.armed)
        }

    @Test fun aggregateFloodIsBoundedAndConvergesToTheLatestState() = Harness().use { h ->
        val request = h.start()
        repeat(10_000) { revision ->
            assertTrue(h.offer(aggregate(request, revision.toLong(), HaPresenceValue.OFF)))
        }
        assertTrue(h.offer(aggregate(request, 10_000L, HaPresenceValue.ON,
            marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get()))))

        h.await { h.status().getString("reason") == "source_active" }
        assertEquals(1, h.status().getInt("source_count"))
    }

    @Test fun `status reports the complete automatic source union`() = Harness().use { h ->
        val request = h.start()
        val sources = (1..32).mapTo(linkedSetOf()) { "binary_sensor.presence_$it" }

        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, sources = sources))

        h.await { h.status().getString("phase") == "live" }
        assertEquals(32, h.status().getInt("source_count"))
    }

    @Test fun staleControllerManagerAndFeedInputsCannotReplaceAcceptedState() = runTest {
        val h = virtualHarness()
        val request = h.start()
        h.offer(aggregate(request, 2L, HaPresenceValue.ON, manager = 4L,
            marker = HaPresenceActivityMarker(2L, SOURCE, 0L)))
        h.await { h.status().getString("reason") == "source_active" }

        h.offer(aggregate(request.copy(controllerEpoch = request.controllerEpoch - 1L), 9L, HaPresenceValue.OFF,
            manager = 9L))
        h.offer(aggregate(request, 3L, HaPresenceValue.OFF, manager = 3L))
        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, manager = 4L))

        h.settle()
        assertEquals("source_active", h.status().getString("reason"))
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun sameMarkerAcrossManagerRefreshDoesNotReplayActivity() = Harness().use { h ->
        val first = h.start()
        val marker = HaPresenceActivityMarker(1L, SOURCE, 0L)
        h.offer(aggregate(first, 0L, HaPresenceValue.OFF, marker = marker))
        h.await { h.status().getString("phase") == "live" }

        h.now.set(5 * MINUTE)
        assertTrue(h.controller.refresh())
        val second = h.awaitRequest(2)
        h.offer(aggregate(second, 0L, HaPresenceValue.OFF, manager = 2L, marker = marker))
        h.now.set(15 * MINUTE)
        h.controller.advanceToForTest(h.now.get())

        h.await { h.screen.isIntendedOff() }
    }

    @Test fun advancedFinalOffMarkerDuringDiscoveryExtendsFromItsOwnTime() = runTest {
        val h = virtualHarness()
        val first = h.start()
        h.offer(aggregate(first, 0L, HaPresenceValue.OFF,
            marker = HaPresenceActivityMarker(1L, SOURCE, 0L)))
        h.await { h.status().getString("phase") == "live" }

        h.now.set(5 * MINUTE)
        h.controller.refresh()
        val second = h.awaitRequest(2)
        h.now.set(8 * MINUTE)
        h.offer(aggregate(second, 1L, HaPresenceValue.OFF, manager = 2L,
            marker = HaPresenceActivityMarker(2L, SOURCE, h.now.get())))
        h.await { h.status().getString("phase") == "live" }

        h.now.set(15 * MINUTE)
        h.controller.advanceToForTest(h.now.get())
        h.settle()
        assertFalse("advanced marker must retain its full lease", h.screen.isIntendedOff())
        h.now.set(23 * MINUTE)
        h.controller.advanceToForTest(h.now.get())
        h.await { h.screen.isIntendedOff() }
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun aNewFeedGenerationAcceptsRevisionZero() = Harness().use { h ->
        val request = h.start()
        h.offer(aggregate(request, 8L, HaPresenceValue.OFF, feed = 1L))
        h.await { h.status().getString("phase") == "live" }
        h.now.set(MINUTE)
        h.offer(aggregate(request, 0L, HaPresenceValue.ON, feed = 2L,
            marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get())))

        h.await { h.status().getString("reason") == "source_active" }
    }

    /** A card playing a camera says so every two seconds: no sleep comes due meanwhile, and its last word starts the delay. */
    @Test fun aWatchedCardRenewsTheSleepDelayAndLightsNothing() = runTest {
        val h = virtualHarness()
        val display = DashboardRendererRig.allocate(ServiceDisplay::class.java)
        for ((name, owner) in listOf("screen" to h.screen, "autoSleep" to h.controller))
            ServiceDisplay::class.java.getDeclaredField(name).apply { isAccessible = true }.set(display, owner)
        fun at(minute: Long) { h.now.set(minute * MINUTE); h.controller.advanceToForTest(h.now.get()); h.settle() }
        h.offer(aggregate(h.start(), 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }

        h.now.set(14 * MINUTE)
        display.noteWatched()
        h.settle()
        at(15)
        assertFalse("the delay started again at 14 minutes", h.screen.isIntendedOff())
        at(30)
        assertTrue("and ran out by itself", h.screen.isIntendedOff())

        display.noteWatched()
        at(31)
        assertTrue("a dark screen stays dark", h.screen.isIntendedOff())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun rawTouchBeforeTapCallbackTrainsExactlyOnce() = Harness().use { h ->
        val epoch = h.sleepAutomatically()
        h.controller.noteTouchForTest(h.now.get(), epoch.generation)
        h.wakeTap.fireTap()

        h.await { h.learning.corrections.size == 1 }
        assertEquals(1, h.learning.corrections.size)
    }

    /** Control for TapWakeRetryTest: an automatic OFF is retried by its own raw-touch path, not the overlay's. */
    @Test fun aFailedTapWakeOfAnAutomaticOffIsRetriedByTheNextRawTouch() = Harness(trackBacklightPower = true).use { h ->
        val epoch = h.sleepAutomatically()
        h.refuseWakes(true)
        h.wakeTap.fireTap()
        assertTrue("the tap's wake failed", h.screen.isIntendedOff())

        h.refuseWakes(false)
        assertFalse("nothing lit the screen meanwhile", h.backlightPowered())
        h.controller.noteTouchForTest(h.now.get(), epoch.generation)

        h.await { !h.screen.isIntendedOff() }
        assertTrue(h.backlightPowered())
        h.await { h.learning.corrections.size == 1 }
    }

    @Test fun tapCallbackBeforeQueuedRawTouchTrainsExactlyOnce() = runTest {
        val h = virtualHarness()
        val epoch = h.sleepAutomatically()
        h.wakeTap.fireTap()
        h.controller.noteTouchForTest(h.now.get(), epoch.generation)

        h.await { h.learning.corrections.size == 1 }
        h.settle()
        assertEquals(1, h.learning.corrections.size)
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun visibleNoOverlayFallbackNeverReportsOrLearnsAnAutomaticSleep() = runTest {
        val h = virtualHarness(wakeTapAvailable = false)
        try {
            val awakeLevel = h.backlight.getBrightness()
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }
            h.now.set(15 * MINUTE)
            h.controller.advanceToForTest(h.now.get())
            h.settle()

            assertEquals(ScreenOff.BRIGHTNESS_ZERO, h.screen.routeSelection().selected)
            assertTrue("the fallback remains visible", h.backlight.getBrightness() > 0)
            assertFalse("a visible fallback must not report screen OFF", h.screenChanges.contains(false))

            h.now.addAndGet(MINUTE)
            h.controller.noteTouchForTest(h.now.get(), h.screen.currentOffGeneration())
            h.settle()
            assertFalse("touch must release the automatic dim", h.screen.isIntendedOff())
            assertEquals("touch must restore the pre-dim brightness", awakeLevel, h.backlight.getBrightness())
            assertTrue("touching a visible fallback is not a premature wake", h.learning.corrections.isEmpty())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun disablingAutoSleepRestoresItsRefusedVisibleDim() = runTest {
        val h = virtualHarness(wakeTapAvailable = false)
        try {
            val awakeLevel = h.backlight.getBrightness()
            h.prepareAutomaticSleep()
            assertTrue(h.backlight.getBrightness() in 1 until awakeLevel)

            h.setEnabled(false)
            h.settle()

            assertFalse("disabling must release the automatic dim", h.screen.isIntendedOff())
            assertEquals(awakeLevel, h.backlight.getBrightness())
            assertFalse(h.screenChanges.contains(false))
            assertTrue(h.learning.corrections.isEmpty())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun disablingAutoSleepLeavesALaterManualDimAlone() = runTest {
        val h = virtualHarness(wakeTapAvailable = false)
        try {
            h.prepareAutomaticSleep()
            assertEquals(SleepOutcome.REFUSED, h.screen.sleep())
            val manualLevel = h.backlight.getBrightness()

            h.setEnabled(false)
            h.settle()

            assertTrue("manual OFF owns the later dim", h.screen.isIntendedOff())
            assertEquals(manualLevel, h.backlight.getBrightness())
            assertFalse(h.screenChanges.contains(false))
            assertTrue(h.learning.corrections.isEmpty())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun confirmedAutomaticSleepReportsOffAndLearnsItsPrematureTapWake() = runTest {
        val h = virtualHarness()
        try {
            h.prepareAutomaticSleep()
            h.settle()
            assertEquals(listOf(false), h.screenChanges.toList())

            h.now.addAndGet(MINUTE)
            h.wakeTap.fireTap()
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertEquals(1, h.learning.corrections.size)
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun sourceWakeThenTouchNeverManufacturesTapProof() = runTest {
        val h = virtualHarness()
        val request = h.prepareAutomaticSleep()
        h.now.incrementAndGet()
        h.offer(aggregate(request, 1L, HaPresenceValue.ON,
            marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get())))
        h.await { !h.screen.isIntendedOff() }

        h.controller.noteTouchForTest(h.now.incrementAndGet(), null)
        h.settle()
        assertTrue(h.learning.corrections.isEmpty())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun proximityCannotWakeAutomaticOrManualOffEvenWhenQueuedBeforeOff() = runTest {
        for (automatic in listOf(false, true)) {
            val h = Harness(this, StandardTestDispatcher(testScheduler))
            assertTrue(h.controller.start())
            runCurrent()
            val request = h.requests.single()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            runCurrent()
            if (automatic) {
                h.now.set(15 * MINUTE)
                h.controller.advanceToForTest(h.now.get())
                runCurrent()
                assertTrue(h.screen.isIntendedOff())
                assertTrue(h.controller.noteProximityState(true))
            } else {
                assertTrue(h.controller.noteProximityState(true))
                h.screen.sleep()
            }
            val generation = h.screen.currentOffGeneration()
            runCurrent()
            assertEquals(generation, h.screen.currentOffGeneration())
            assertTrue(h.learning.corrections.isEmpty())
            assertFalse(h.learning.events.contains("gap"))
            h.closeWithVirtualTime { runCurrent() }
        }
    }

    @Test fun proximityOnlyExtendsLocalEvidenceWhileScreenIsProvenLit() = runTest {
        val h = Harness(this, StandardTestDispatcher(testScheduler))
        assertTrue(h.controller.start())
        runCurrent()
        val request = h.requests.single()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF,
            marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get())))
        runCurrent()
        h.now.set(MINUTE)
        h.backlight.level = 0
        assertTrue(h.controller.noteProximityState(true))
        runCurrent()
        assertFalse(h.learning.events.contains("gap"))
        assertTrue(h.controller.noteProximityState(false))
        runCurrent()
        h.backlight.level = 160
        assertTrue(h.controller.noteProximityState(true))
        runCurrent()
        assertTrue(h.learning.events.contains("gap"))
        assertFalse(h.screen.isIntendedOff())
        h.closeWithVirtualTime { runCurrent() }
    }

    @Test fun genericScreenWakeThenTouchNeverManufacturesTapProof() = runTest {
        val h = virtualHarness()
        h.prepareAutomaticSleep()
        h.screen.wake()
        h.await { !h.screen.isIntendedOff() }

        h.controller.noteTouchForTest(h.now.incrementAndGet(), null)
        h.settle()
        assertTrue(h.learning.corrections.isEmpty())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun reconnectWakeThenTouchNeverManufacturesTapProof() = runTest {
        val h = virtualHarness()
        val request = h.prepareAutomaticSleep()
        h.offer(aggregate(request, 1L, HaPresenceValue.OFF,
            phase = HaPresencePhase.RECONNECTING, hydrated = false))
        advanceTimeBy(PRESENCE_GAP_GRACE_MS)
        h.await { !h.screen.isIntendedOff() }

        h.controller.noteTouchForTest(h.now.incrementAndGet(), null)
        h.settle()
        assertTrue(h.learning.corrections.isEmpty())
        h.closeWithVirtualTime(::runCurrent)
    }

    // GH25b: a connection drop or a route change is not a presence change. PaneldService refreshes the
    // controller when the route epoch moves (refresh(), then the current proximity reading in panel mode),
    // and the presence manager answers a refreshed request with AUTHENTICATING, CONNECTING, then a new feed.

    @Test fun `a presence socket drop leaves an auto-slept screen off and does not restart its lease`() = runTest {
        val h = virtualHarness()
        val request = h.start()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        val off = h.screen.currentOffGeneration()

        elapse(h, 12 * MINUTE)
        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
        h.settle()
        assertTrue("a dropped presence socket must not wake the screen", h.screen.isIntendedOff())
        elapse(h, 12 * MINUTE + 20_000L)
        h.offer(aggregate(request, 2L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 30 * MINUTE)
        assertTrue("the reconnected feed must not grant a new lease", h.screen.isIntendedOff())
        assertEquals(off, h.screen.currentOffGeneration())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a presence socket drop during a lease keeps its deadline`() = runTest {
        val h = virtualHarness()
        val request = h.start()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 4 * MINUTE)
        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
        elapse(h, 5 * MINUTE)
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
        h.await { h.status().getString("phase") == "live" }

        elapse(h, 10 * MINUTE - 1L)
        assertFalse(h.screen.isIntendedOff())
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a route change leaves an auto-slept screen off and does not restart its lease`() = runTest {
        val h = virtualHarness()
        val first = h.start()
        h.offer(aggregate(first, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        val off = h.screen.currentOffGeneration()

        elapse(h, 12 * MINUTE)
        assertTrue(h.controller.refresh())
        val second = h.awaitRequest(2)
        h.offer(aggregate(second, 0L, HaPresenceValue.UNAVAILABLE, manager = 2L, feed = -1L,
            phase = HaPresencePhase.AUTHENTICATING, hydrated = false, sources = emptySet()))
        h.settle()
        assertTrue("a route change must not wake the screen", h.screen.isIntendedOff())
        h.offer(aggregate(second, 0L, HaPresenceValue.OFF, manager = 2L, feed = -1L,
            phase = HaPresencePhase.CONNECTING, hydrated = false))
        h.settle()
        assertTrue(h.screen.isIntendedOff())
        elapse(h, 12 * MINUTE + 20_000L)
        h.offer(aggregate(second, 0L, HaPresenceValue.OFF, manager = 2L, feed = 2L))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 30 * MINUTE)
        assertTrue("the new route's feed must not grant a new lease", h.screen.isIntendedOff())
        assertEquals(off, h.screen.currentOffGeneration())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a route change during a lease keeps its deadline`() = runTest {
        val h = virtualHarness()
        val first = h.start()
        h.offer(aggregate(first, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 4 * MINUTE)
        assertTrue(h.controller.refresh())
        val second = h.awaitRequest(2)
        h.offer(aggregate(second, 0L, HaPresenceValue.UNAVAILABLE, manager = 2L, feed = -1L,
            phase = HaPresencePhase.AUTHENTICATING, hydrated = false, sources = emptySet()))
        elapse(h, 5 * MINUTE)
        h.offer(aggregate(second, 0L, HaPresenceValue.OFF, manager = 2L, feed = 2L))
        h.await { h.status().getString("phase") == "live" }

        elapse(h, 10 * MINUTE - 1L)
        assertFalse(h.screen.isIntendedOff())
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `in panel mode a route change and a presence socket drop leave an auto-slept screen off`() = runTest {
        val h = virtualHarness(source = "panel")
        h.start()
        assertTrue(h.controller.noteProximityState(false))
        h.await { h.status().getBoolean("available") }
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        val off = h.screen.currentOffGeneration()

        elapse(h, 12 * MINUTE)
        assertTrue(h.controller.refresh())
        assertTrue(h.controller.noteProximityState(false))
        val second = h.awaitRequest(2)
        h.offer(aggregate(second, 1L, HaPresenceValue.OFF, manager = 2L,
            phase = HaPresencePhase.RECONNECTING, hydrated = false))
        h.settle()
        assertTrue("panel mode must ignore the Home Assistant connection", h.screen.isIntendedOff())
        assertEquals(off, h.screen.currentOffGeneration())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `in panel mode a route change during a lease keeps its deadline`() = runTest {
        val h = virtualHarness(source = "panel")
        h.start()
        assertTrue(h.controller.noteProximityState(false))
        h.await { h.status().getBoolean("available") }
        elapse(h, 4 * MINUTE)
        assertTrue(h.controller.refresh())
        assertTrue(h.controller.noteProximityState(false))
        h.settle()

        elapse(h, 10 * MINUTE - 1L)
        assertFalse(h.screen.isIntendedOff())
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a presence gap past its grace wakes the screen for one lease that the returning feed keeps`() = runTest {
        val h = virtualHarness()
        val request = h.start()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }

        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
        elapse(h, 10 * MINUTE + PRESENCE_GAP_GRACE_MS - 1L)
        assertTrue("a gap shorter than the grace holds the screen", h.screen.isIntendedOff())
        elapse(h, 10 * MINUTE + PRESENCE_GAP_GRACE_MS)
        h.await { !h.screen.isIntendedOff() }
        elapse(h, h.now.get() + MINUTE)

        val wokenAt = 10 * MINUTE + PRESENCE_GAP_GRACE_MS
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
        h.await { h.status().getString("phase") == "live" }
        assertEquals("source_loss_wake", h.status().getString("reason"))
        elapse(h, wokenAt + 10 * MINUTE - 1L)
        assertFalse(h.screen.isIntendedOff())
        elapse(h, wokenAt + 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `another Area or another Home Assistant re-evaluates and wakes an auto-slept screen`() = runTest {
        val h = virtualHarness()
        var request = h.start()
        var manager = 1L
        fun sleepOnLiveFeed(sources: Set<String>) {
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF, manager = manager, feed = manager, sources = sources))
            h.await { h.status().getString("phase") == "live" }
            elapse(h, h.now.get() + 10 * MINUTE)
            h.await { h.screen.isIntendedOff() }
        }
        sleepOnLiveFeed(setOf(SOURCE))
        listOf<() -> Unit>({ h.moveTo(area = "Kitchen") }, { h.moveTo(url = "https://other-ha") }).forEach { move ->
            move()
            manager++
            request = h.awaitRequest(manager.toInt())
            h.offer(aggregate(request, 0L, HaPresenceValue.UNAVAILABLE, manager = manager, feed = -1L,
                phase = HaPresencePhase.AUTHENTICATING, hydrated = false, sources = emptySet()))
            h.await { !h.screen.isIntendedOff() }
            sleepOnLiveFeed(setOf(OTHER_SOURCE))
        }
        assertEquals("Kitchen", h.requests.last().preferredAreaName)
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a route change that finds other sources in the Area re-evaluates and wakes an auto-slept screen`() =
        runTest {
            val h = virtualHarness()
            val first = h.start()
            h.offer(aggregate(first, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }
            elapse(h, 10 * MINUTE)
            h.await { h.screen.isIntendedOff() }

            assertTrue(h.controller.refresh())
            val second = h.awaitRequest(2)
            h.offer(aggregate(second, 0L, HaPresenceValue.UNAVAILABLE, manager = 2L, feed = -1L,
                phase = HaPresencePhase.AUTHENTICATING, hydrated = false, sources = emptySet()))
            h.offer(aggregate(second, 0L, HaPresenceValue.OFF, manager = 2L, feed = 2L,
                sources = setOf(SOURCE, OTHER_SOURCE)))
            h.await { !h.screen.isIntendedOff() }
            assertEquals("source_activity_lease", h.status().getString("reason"))
            h.closeWithVirtualTime(::runCurrent)
        }

    @Test fun `a discovery that cannot reach Home Assistant after a route change is held like the drop`() = runTest {
        val h = virtualHarness()
        val request = h.prepareAutomaticSleep()
        assertTrue(h.controller.refresh())
        val second = h.awaitRequest(2)
        h.offer(aggregate(second, 0L, HaPresenceValue.UNAVAILABLE, manager = 2L, feed = -1L,
            phase = HaPresencePhase.DISCOVERY_FAILED, detail = "registry_transport", hydrated = false,
            sources = emptySet()))
        h.settle()
        assertTrue(h.screen.isIntendedOff())
        assertEquals(request.preferredAreaName, second.preferredAreaName)
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun `a resolved presence outcome wakes an auto-slept screen without waiting for the grace`() {
        listOf(
            HaPresencePhase.AUTH_FAILED to "",
            HaPresencePhase.NO_INCLUDED_SOURCES to "",
            HaPresencePhase.NO_CREDIBLE_SOURCES to "no_device_source",
            HaPresencePhase.DISCOVERY_FAILED to "registry_projection",
            HaPresencePhase.NO_AREA to "no_area",
            HaPresencePhase.STOPPED to "",
            HaPresencePhase.DISABLED to "",
        ).forEach { (phase, detail) ->
            runTest {
                val h = virtualHarness()
                val request = h.prepareAutomaticSleep()
                h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE, manager = 2L, phase = phase,
                    detail = detail, hydrated = false, sources = emptySet()))
                h.settle()
                assertFalse("$phase must not be held", h.screen.isIntendedOff())
                h.closeWithVirtualTime(::runCurrent)
            }
        }
    }

    @Test fun `a held gap ends when auto-sleep moves to the panel sensor`() = runTest {
        val h = virtualHarness()
        val request = h.start()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
        h.await { h.status().getString("phase") == "live" }
        h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
        h.settle()

        h.sourceSetting.set("panel")
        assertTrue(h.controller.refresh())
        assertTrue(h.controller.noteProximityState(false))
        h.await { h.status().getString("source") == "panel" && h.status().getBoolean("available") }
        elapse(h, 10 * MINUTE)
        h.await { h.screen.isIntendedOff() }
        val off = h.screen.currentOffGeneration()
        elapse(h, 10 * MINUTE + PRESENCE_GAP_GRACE_MS + MINUTE)
        assertTrue("the Home Assistant gap must not reach the panel policy", h.screen.isIntendedOff())
        assertEquals(off, h.screen.currentOffGeneration())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun staleDeadlineCannotActuateAcrossRefresh() = runTest {
        val h = Harness(this, StandardTestDispatcher(testScheduler))
        assertTrue(h.controller.start())
        runCurrent()
        val first = h.requests.single()
        h.offer(aggregate(first, 0L, HaPresenceValue.OFF))
        runCurrent()
        assertEquals("live", h.status().getString("phase"))
        val staleToken = h.controller.deadlineTokenForTest()

        h.now.set(5 * MINUTE)
        h.controller.refresh()
        runCurrent()
        val second = h.requests[1]
        h.offer(aggregate(second, 1L, HaPresenceValue.OFF, manager = 2L))
        runCurrent()
        assertEquals(1L, h.controller.feedPositionForTest()?.revision)
        assertNotEquals(staleToken, h.controller.deadlineTokenForTest())
        h.now.set(10 * MINUTE)
        h.controller.advanceToForTest(10 * MINUTE, staleToken)
        runCurrent()

        assertFalse(h.screen.isIntendedOff())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun disabledConfigurationOwnsNoPeriodicRefresh() = runTest {
        val h = virtualHarness(enabled = false)
        h.start()
        advanceTimeBy(2 * DAY)
        h.settle()
        assertEquals(1, h.requests.size)
        assertFalse(h.requests.single().enabled)
        assertEquals(0L, h.managerRefreshes.get())
        h.closeWithVirtualTime(::runCurrent)
    }

    @Test fun disablingWakesTheExactAutomaticOffEpoch() = Harness().use { h ->
        h.prepareAutomaticSleep()
        h.setEnabled(false)

        h.await { !h.screen.isIntendedOff() }
        assertFalse(h.awaitRequest(2).enabled)
    }

    @Test fun closeRejectsNewAggregatesAfterDrainingAndFlushing() {
        val h = Harness()
        val request = h.start()
        assertTrue(h.offer(aggregate(request, 0L, HaPresenceValue.OFF)))

        assertTrue(h.controller.closeAndJoin(2_000L))

        assertTrue(h.managerClosed.get())
        assertTrue(h.learning.flushed.get())
        assertFalse(h.offer(aggregate(request, 1L, HaPresenceValue.ON)))
        h.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test fun closeDrainsAdmittedEvidenceBeforeFlushWithoutActuating() = runTest {
        val h = Harness(this, StandardTestDispatcher(testScheduler))
        assertTrue(h.controller.start())
        runCurrent()
        val request = h.requests.single()
        h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
        runCurrent()
        h.now.set(15 * MINUTE)
        h.controller.advanceToForTest(h.now.get())
        runCurrent()
        assertTrue(h.screen.isIntendedOff())
        val ownedGeneration = h.screen.currentOffGeneration()
        h.now.incrementAndGet()
        assertTrue(h.offer(aggregate(request, 1L, HaPresenceValue.OFF,
            marker = HaPresenceActivityMarker(1L, SOURCE, h.now.get()))))
        assertTrue(h.controller.noteTouchForTest(h.now.get(), null))

        val closeResult = AtomicBoolean()
        val closer = Thread { closeResult.set(h.controller.closeAndJoin(2_000L)) }.apply { start() }
        while (!h.managerClosed.get()) Thread.yield()
        runCurrent()
        closer.join(2_000L)

        assertTrue(closeResult.get())
        assertEquals(ownedGeneration, h.screen.currentOffGeneration())
        assertTrue("admitted evidence must precede terminal flush: ${h.learning.events}",
            h.learning.events.indexOf("gap") in 0 until h.learning.events.indexOf("flush"))
    }

    @Test fun configureRaceCannotReopenTerminalAdmission() {
        val h = Harness()
        h.start()
        val running = AtomicBoolean(true)
        val refresher = Thread {
            while (running.get()) h.controller.refresh()
        }.apply { start() }

        assertTrue(h.controller.closeAndJoin(2_000L))
        running.set(false)
        refresher.join(1_000L)
        val settledRequests = h.requests.size
        repeat(100) { assertFalse(h.controller.refresh()) }
        assertEquals(settledRequests, h.requests.size)
        assertFalse(h.offer(HaPresenceAggregate()))
        h.scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }

    @Test fun `no presence device in Home Assistant falls back to the touch delay`() {
        listOf(
            HaPresencePhase.NO_AREA to "no_area",
            HaPresencePhase.NO_CREDIBLE_SOURCES to "no_device_source",
            HaPresencePhase.NO_INCLUDED_SOURCES to "",
        ).forEach { (phase, detail) ->
            runTest {
                val h = virtualHarness()
                val request = h.prepareAutomaticSleep()
                h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE, manager = 2L, phase = phase,
                    detail = detail, hydrated = false, sources = emptySet()))
                h.settle()
                assertFalse("$phase wakes the screen it slept", h.screen.isIntendedOff())
                val status = h.status()
                assertEquals(phase.name.lowercase(), status.getString("phase"))
                assertEquals("no_presence_device", status.getString("reason"))
                assertTrue(status.toString(), status.getBoolean("available"))

                val start = h.now.get()
                elapse(h, start + 29_000L)
                assertFalse("$phase sleeps after the touch delay, not before", h.screen.isIntendedOff())
                elapse(h, start + 30_000L)
                assertTrue("$phase sleeps after the touch delay", h.screen.isIntendedOff())

                // A device appearing in Home Assistant ends the fallback.
                h.offer(aggregate(request, 2L, HaPresenceValue.ON, manager = 3L, feed = 2L))
                h.await { h.status().getString("phase") == "live" && h.status().getString("reason") != "no_presence_device" }
                h.closeWithVirtualTime(::runCurrent)
            }
        }
    }

    @Test fun `a transient Home Assistant failure does not fall back to the touch delay`() = runTest {
        val h = virtualHarness()
        val request = h.prepareAutomaticSleep()
        h.offer(aggregate(request, 1L, HaPresenceValue.UNAVAILABLE, manager = 2L, phase = HaPresencePhase.AUTH_FAILED,
            hydrated = false, sources = emptySet()))
        h.settle()
        assertFalse(h.screen.isIntendedOff())
        elapse(h, h.now.get() + 60_000L)
        assertFalse("an outage pauses auto-sleep", h.screen.isIntendedOff())
        assertEquals("auth_failed", h.status().getString("phase"))
        h.closeWithVirtualTime(::runCurrent)
    }

    /** Moves the panel clock and the virtual scheduler together, so a scheduled deadline fires on its own. */
    private fun TestScope.elapse(h: Harness, toMs: Long) {
        val step = toMs - h.now.get()
        require(step >= 0L)
        h.now.set(toMs)
        advanceTimeBy(step)
        runCurrent()
    }

    // -- Room lights count as presence: every Presence mode through the controller ------------------------------

    /** Every controller source a Presence mode maps to: Automatic, Manual and Hybrid use the panel's own sensor. */
    private val lightModes = PresenceModeSources.entries

    private enum class PresenceModeSources(val source: String) { HOME_ASSISTANT("home_assistant"), PANEL("panel"), TOUCH("touch") }

    @Test fun `every Presence mode maps to one of the sources the room-light table covers`() {
        io.panelassistant.android.PresenceMode.entries.forEach { mode ->
            assertTrue(mode.wire, lightModes.any { it.source == autoSleepSourceFor(mode) })
        }
    }

    /** Starts [h] in [mode] with no one present: Home Assistant says off, the proximity sensor says far. */
    private fun ready(h: Harness, mode: PresenceModeSources) {
        val request = h.start()
        when (mode) {
            PresenceModeSources.HOME_ASSISTANT -> {
                h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
                h.await { h.status().getString("phase") == "live" }
            }
            PresenceModeSources.PANEL -> {
                assertTrue(h.controller.noteProximityState(false))
                h.await { h.status().getBoolean("available") }
            }
            PresenceModeSources.TOUCH -> h.await { h.status().getBoolean("available") }
        }
    }

    private fun Harness.at(ms: Long) {
        now.set(ms)
        controller.advanceToForTest(ms)
        settle()
    }

    private fun Harness.lit(edges: Long, live: Boolean = true) { lights(mapOf(LAMP to HaPresenceValue.ON), edges, live); settle() }
    private fun Harness.dark(edges: Long) { lights(mapOf(LAMP to HaPresenceValue.OFF), edges); settle() }

    @Test fun `a lit light holds the screen, its off sleeps it at once, its next on wakes it, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                assertFalse("$mode: a lit light holds the screen past every lease", h.screen.isIntendedOff())
                assertEquals("$mode", "room_light_on", h.status().getString("reason"))
                assertEquals(1, h.status().getJSONObject("room_lights").getInt("on"))

                h.dark(edges = 0)
                assertTrue("$mode: the last light off ends the hold at once", h.screen.isIntendedOff())

                // A touch straight after a light's sleep is the room carrying on, not a premature sleep to learn from.
                h.now.set(HOUR + 5_000L)
                h.wakeTap.fireTap()
                h.settle()
                assertFalse("$mode: tap wakes", h.screen.isIntendedOff())
                assertTrue("$mode: no correction", h.learning.corrections.isEmpty())

                h.at(3 * HOUR)
                assertTrue("$mode: sleeps again once the touch hold ends", h.screen.isIntendedOff())
                h.lit(edges = 1)
                assertFalse("$mode: an observed off-to-on wakes the screen", h.screen.isIntendedOff())
                h.dark(edges = 1)
                assertTrue("$mode: a light's wake carries no lease of its own", h.screen.isIntendedOff())
                assertTrue(h.learning.corrections.isEmpty())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `the owner's screen-off wins while a light is on, and the next light on wakes it, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.screen.sleep()
                h.settle()
                h.at(HOUR)
                assertTrue("$mode: a lit light never wakes a manual off by itself", h.screen.isIntendedOff())
                h.dark(edges = 0)
                assertTrue(h.screen.isIntendedOff())
                h.lit(edges = 1)
                assertFalse("$mode: the next off-to-on wakes it", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `an unavailable light never counts and unavailable to on is no wake, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                assertFalse(h.screen.isIntendedOff())
                h.lights(mapOf(LAMP to null), 0)
                h.settle()
                assertTrue("$mode: a light Home Assistant reports unavailable stops counting", h.screen.isIntendedOff())
                assertEquals(1, h.status().getJSONObject("room_lights").getInt("unavailable"))
                h.lit(edges = 0)
                assertTrue("$mode: unavailable to on is not an edge", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }

            val u = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(u, mode)
                u.lights(mapOf(LAMP to null, DESK to HaPresenceValue.OFF), 0)
                u.settle()
                u.at(HOUR)
                assertTrue("$mode: an unknown light never holds", u.screen.isIntendedOff())
            } finally { u.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `a lost light stream is no light change, and the hydration after it decides, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                h.lit(edges = 0, live = false)
                h.at(2 * HOUR)
                assertFalse("$mode: a stream blip never sleeps a lit room", h.screen.isIntendedOff())
                h.lit(edges = 0)
                h.at(3 * HOUR)
                assertFalse("$mode: hydration still on keeps holding", h.screen.isIntendedOff())
                assertFalse("$mode: no sleep call", h.screenChanges.contains(false))

                h.lit(edges = 0, live = false)
                h.dark(edges = 0)
                assertTrue("$mode: hydration off releases as a normal off", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `a returning Home Assistant feed waits for room lights before sleeping`() = runTest {
        val litOnReturn = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = litOnReturn.start()
            litOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            litOnReturn.await { litOnReturn.status().getString("phase") == "live" }
            litOnReturn.dark(edges = 0)

            litOnReturn.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            litOnReturn.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = false)
            litOnReturn.settle()

            litOnReturn.now.set(2 * HOUR)
            litOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            litOnReturn.settle()
            assertFalse("must not sleep on returning presence before returning lights arrive", litOnReturn.screen.isIntendedOff())

            litOnReturn.lit(edges = 0)
            assertFalse("light that came on during outage holds the screen on", litOnReturn.screen.isIntendedOff())

            litOnReturn.dark(edges = 0)
            assertTrue("sleeps once the light turns off", litOnReturn.screen.isIntendedOff())
        } finally { litOnReturn.closeWithVirtualTime(::runCurrent) }

        val darkOnReturn = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = darkOnReturn.start()
            darkOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            darkOnReturn.await { darkOnReturn.status().getString("phase") == "live" }
            darkOnReturn.dark(edges = 0)

            darkOnReturn.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            darkOnReturn.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = false)
            darkOnReturn.settle()

            darkOnReturn.now.set(2 * HOUR)
            darkOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            darkOnReturn.settle()
            assertFalse("waits until returning lights confirm off", darkOnReturn.screen.isIntendedOff())

            darkOnReturn.dark(edges = 0)
            assertTrue("sleeps at once once returning lights confirm off", darkOnReturn.screen.isIntendedOff())
        } finally { darkOnReturn.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a lamp turning off during an outage does not train the learned lease on a prompt tap after reconnect`() = runTest {
        val h = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }
            h.lit(edges = 0)

            // Let the initial presence lease expire so only the room light holds the screen on.
            h.at(11 * MINUTE)
            assertFalse(h.screen.isIntendedOff())

            h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            h.lit(edges = 0, live = false)

            // Reconnect at 710 s with both presence and lamp off (presence first, as HaExactEntityStreamOwner publishes).
            h.now.set(710_000L)
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            h.settle()
            h.dark(edges = 0)
            assertTrue("sleeps once returning lights report the lamp off", h.screen.isIntendedOff())

            // A prompt tap 5 s later follows a lamp-off sleep, not a lease expiry, so learning stays untouched.
            h.now.set(715_000L)
            h.wakeTap.fireTap()
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertTrue("lamp-off sleep across reconnect must not add a correction", h.learning.corrections.isEmpty())
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS, h.status().getLong("learned_lease_ms"))
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a repeated OFF presence coalesced after returning lamp OFF still preserves no learning on prompt tap`() = runTest {
        val h = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = h.start()
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            h.await { h.status().getString("phase") == "live" }
            h.lit(edges = 0)

            // Let the initial presence lease expire so only the room light holds the screen on.
            h.at(11 * MINUTE)
            assertFalse(h.screen.isIntendedOff())

            h.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            h.lit(edges = 0, live = false)
            h.settle()

            // Reconnect at 710 s with OFF presence -> lamp OFF -> repeated OFF presence before draining:
            // Slot.AGGREGATE overwrites with a higher sequence, so Slot.LIGHTS drains before Slot.AGGREGATE.
            h.now.set(710_000L)
            h.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            h.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = true)
            h.offer(aggregate(request, 1L, HaPresenceValue.OFF, feed = 2L))
            h.settle()
            assertTrue("sleeps once both returning presence and returning lamp OFF have drained", h.screen.isIntendedOff())

            // A prompt tap 5 s later still follows a lamp-off sleep, not a lease expiry, so learning stays untouched.
            h.now.set(715_000L)
            h.wakeTap.fireTap()
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertTrue("reordered drain must still preserve lamp-off cause and add no correction", h.learning.corrections.isEmpty())
            assertEquals(MIN_AUTO_SLEEP_LEASE_MS, h.status().getLong("learned_lease_ms"))
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a coalesced outage and reconnect in one drain still waits for returning room lights before sleeping`() = runTest {
        val litOnReturn = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = litOnReturn.start()
            litOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            litOnReturn.await { litOnReturn.status().getString("phase") == "live" }
            litOnReturn.dark(edges = 0)

            // Queue outage at 599.9 s and reconnect (presence OFF, then lamp ON) at 600.1 s before draining.
            litOnReturn.now.set(599_900L)
            litOnReturn.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            litOnReturn.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = false)

            litOnReturn.now.set(600_100L)
            litOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            litOnReturn.lights(mapOf(LAMP to HaPresenceValue.ON), edges = 0, live = true)
            litOnReturn.settle()

            assertFalse("coalesced outage must not sleep on stale OFF before draining returning ON lamp", litOnReturn.screen.isIntendedOff())
            assertTrue("screen must never sleep transiently during the coalesced reconnect", litOnReturn.screenChanges.isEmpty())

            litOnReturn.dark(edges = 0)
            assertTrue("sleeps once the lamp turns off", litOnReturn.screen.isIntendedOff())
        } finally { litOnReturn.closeWithVirtualTime(::runCurrent) }

        val offOnReturn = virtualHarness(source = "home_assistant", roomLights = true)
        try {
            val request = offOnReturn.start()
            offOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF))
            offOnReturn.await { offOnReturn.status().getString("phase") == "live" }
            offOnReturn.dark(edges = 0)

            offOnReturn.now.set(599_900L)
            offOnReturn.offer(aggregate(request, 1L, HaPresenceValue.OFF, phase = HaPresencePhase.RECONNECTING, hydrated = false))
            offOnReturn.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = false)

            offOnReturn.now.set(600_100L)
            offOnReturn.offer(aggregate(request, 0L, HaPresenceValue.OFF, feed = 2L))
            offOnReturn.lights(mapOf(LAMP to HaPresenceValue.OFF), edges = 0, live = true)
            offOnReturn.settle()

            assertTrue("sleeps once the coalesced returning lights confirm OFF", offOnReturn.screen.isIntendedOff())
        } finally { offOnReturn.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `a light no longer counted ends its hold at once, even before the stream is live again, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                assertFalse(h.screen.isIntendedOff())
                // Excluding the last lit light empties the demand: the stream answers with no lights, not live.
                h.lights(emptyMap(), 0, live = false)
                h.settle()
                assertTrue("$mode: an excluded light holds nothing", h.screen.isIntendedOff())
                assertEquals(0, h.status().getJSONObject("room_lights").getInt("count"))
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `the owner's off over a light's sleep still wakes on the next light on, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                h.dark(edges = 0)
                assertTrue(h.screen.isIntendedOff())
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                h.settle()
                h.at(HOUR + MINUTE)
                assertTrue("$mode: the owner's off stays off", h.screen.isIntendedOff())
                h.lit(edges = 1)
                assertFalse("$mode: the first light on wakes the owner's off", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `a light's first live on wakes even when it reaches the controller with its off in one read, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.screen.sleep()
                h.settle()
                // Off then on, both queued before the controller reads its first snapshot: one live edge.
                h.lights(mapOf(LAMP to HaPresenceValue.OFF), 0)
                h.lights(mapOf(LAMP to HaPresenceValue.ON), 1)
                h.settle()
                assertFalse("$mode: the coalesced off-to-on wakes", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }

            val hydrated = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(hydrated, mode)
                hydrated.screen.sleep()
                hydrated.settle()
                hydrated.lit(edges = 0)
                assertTrue("$mode: hydration on alone stays dark", hydrated.screen.isIntendedOff())
            } finally { hydrated.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `a light edge older than the owner's screen-off never reverses it, a fresh one does, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.dark(edges = 0)
                assertFalse(h.screen.isIntendedOff())
                // The edge is admitted while the screen is awake, then the owner turns it off before the controller reads it.
                h.lights(mapOf(LAMP to HaPresenceValue.ON), 1)
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                h.settle()
                assertTrue("$mode: an older edge never reverses the owner's off", h.screen.isIntendedOff())

                h.dark(edges = 1)
                h.lit(edges = 2)
                assertFalse("$mode: a fresh off-to-on after the owner's off wakes", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `through the real stream, only an edge observed after the owner's off wakes it, however it is delivered`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            val connection = LightConnection()
            val stream = io.panelassistant.android.sensors.HaExactEntityStreamOwner(
                scope = backgroundScope,
                auth = io.panelassistant.android.sensors.HaApiSessionProvider {
                    io.panelassistant.android.sensors.HaApiSession("https://ha.example", "token", owner = LIGHT_OWNER)
                },
                transport = LightTransport(connection, lightState("off")),
                workerDispatcher = StandardTestDispatcher(testScheduler),
            )
            // The stream's deliveries wait here, so a test decides when Auto sleep hears them.
            val held = mutableListOf<HaRoomLightSnapshot>()
            stream.bindLights { held += it }
            fun release(last: Boolean = false) {
                val out = if (last) listOfNotNull(held.lastOrNull()) else held.toList()
                held.clear()
                out.forEach(h::deliver)
                h.settle()
            }
            try {
                ready(h, mode)
                stream.replaceLightSources(setOf(LAMP))
                repeat(3) { runCurrent() }
                release()
                assertTrue(h.status().getJSONObject("room_lights").getInt("count") == 1)

                // Observed before the owner's off, delivered after it: stays dark.
                connection.send(LAMP, "on"); runCurrent()
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                release()
                assertTrue("$mode: an edge observed before the owner's off never reverses it", h.screen.isIntendedOff())

                // Coalesced: off then on observed after the owner's off, only the last delivered: wakes.
                connection.send(LAMP, "off"); connection.send(LAMP, "on"); runCurrent()
                release(last = true)
                assertFalse("$mode: a coalesced edge after the owner's off wakes", h.screen.isIntendedOff())

                // Split: a fresh off then on, each delivered on its own, after a new owner's off: wakes.
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                h.settle()
                connection.send(LAMP, "off"); runCurrent(); release()
                assertTrue(h.screen.isIntendedOff())
                connection.send(LAMP, "on"); runCurrent(); release()
                assertFalse("$mode: a split edge after the owner's off wakes", h.screen.isIntendedOff())
            } finally {
                stream.close()
                h.closeWithVirtualTime(::runCurrent)
            }
        }
    }

    @Test fun `through the real stream, an initial on from hydration leaves the owner's off dark`() = runTest {
        val h = virtualHarness(source = "touch", roomLights = true)
        val stream = io.panelassistant.android.sensors.HaExactEntityStreamOwner(
            scope = backgroundScope,
            auth = io.panelassistant.android.sensors.HaApiSessionProvider {
                io.panelassistant.android.sensors.HaApiSession("https://ha.example", "token", owner = LIGHT_OWNER)
            },
            transport = LightTransport(LightConnection(), lightState("on")),
            workerDispatcher = StandardTestDispatcher(testScheduler),
        )
        stream.bindLights { h.deliver(it) }
        try {
            ready(h, PresenceModeSources.TOUCH)
            assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
            h.settle()
            stream.replaceLightSources(setOf(LAMP))
            repeat(3) { runCurrent() }
            assertEquals(1, h.status().getJSONObject("room_lights").getInt("on"))
            assertTrue("hydration is no edge", h.screen.isIntendedOff())
        } finally {
            stream.close()
            h.closeWithVirtualTime(::runCurrent)
        }
    }

    private class LightConnection : io.panelassistant.android.sensors.HaExactEntityConnection {
        val messages = kotlinx.coroutines.channels.Channel<io.panelassistant.android.sensors.HaExactSocketMessage>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
        private var observedAt = 2_000L
        fun send(entityId: String, state: String) {
            observedAt += 1_000L
            messages.trySend(io.panelassistant.android.sensors.HaExactSocketMessage.State(entityId, lightState(state, observedAt)))
        }
        override suspend fun receive() = messages.receive()
        override suspend fun ping(id: Int) { messages.send(io.panelassistant.android.sensors.HaExactSocketMessage.Pong(id)) }
        override suspend fun close() { messages.close() }
    }

    private class LightTransport(
        private val connection: LightConnection,
        private val hydration: JSONObject,
    ) : io.panelassistant.android.sensors.HaExactEntityStreamTransport {
        override suspend fun subscribe(baseUrl: String, accessToken: String, entityIds: Set<String>) = connection
        override suspend fun state(baseUrl: String, accessToken: String, entityId: String) = hydration
    }

    @Test fun `the room-light owner's answer during construction is taken, and its edge count is the baseline`() = runTest {
        val h = virtualHarness(source = "touch", roomLights = true, lightsBindAtOnce = true)
        try {
            ready(h, PresenceModeSources.TOUCH)
            assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
            h.settle()
            h.dark(edges = 0)
            h.lit(edges = 1)
            assertFalse("the first live edge after startup wakes", h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `turning the switch on while a light is lit is no wake, and holds from then on, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = false)
            try {
                ready(h, mode)
                h.lit(edges = 3)
                h.at(HOUR)
                assertTrue("$mode: with the switch off a lit light counts for nothing", h.screen.isIntendedOff())
                h.setRoomLights(true)
                h.settle()
                assertTrue("$mode: enabling is not an edge", h.screen.isIntendedOff())
                h.dark(edges = 3)
                h.lit(edges = 4)
                assertFalse("$mode: the next off-to-on wakes", h.screen.isIntendedOff())
                h.at(3 * HOUR)
                assertFalse("$mode: and the lit light holds from then on", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `with Auto sleep off, or no lights to count, lights change nothing, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val off = virtualHarness(source = mode.source, enabled = false, roomLights = true)
            try {
                off.start()
                off.settle()
                off.screen.sleep()
                off.lit(edges = 0)
                off.dark(edges = 0)
                off.lit(edges = 1)
                assertTrue("$mode: Auto sleep off never wakes for a light", off.screen.isIntendedOff())
            } finally { off.closeWithVirtualTime(::runCurrent) }

            val none = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(none, mode)
                none.lights(emptyMap(), 0)
                none.settle()
                none.at(HOUR)
                assertTrue("$mode: no lights in the Area sleeps as with the switch off", none.screen.isIntendedOff())
                assertEquals(0, none.status().getJSONObject("room_lights").getInt("count"))
            } finally { none.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `a light off within the touch delay waits for it, in every mode`() = runTest {
        lightModes.forEach { mode ->
            val h = virtualHarness(source = mode.source, roomLights = true)
            try {
                ready(h, mode)
                h.lit(edges = 0)
                h.at(HOUR)
                assertTrue(h.controller.noteTouchForTest(HOUR, null))
                h.settle()
                h.now.set(HOUR + 1_000L)
                h.dark(edges = 0)
                assertFalse("$mode: not within the touch delay of the last touch", h.screen.isIntendedOff())
                if (mode == PresenceModeSources.TOUCH) {
                    h.at(HOUR + 29_999L)
                    assertFalse(h.screen.isIntendedOff())
                    h.at(HOUR + 30_000L)
                    assertTrue("touch: off exactly at the touch delay", h.screen.isIntendedOff())
                } else {
                    h.at(2 * HOUR)
                    assertTrue("$mode: off once the touch hold ends", h.screen.isIntendedOff())
                }
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `touch wake after owner off starts a normal countdown in touch mode in both event orders`() = runTest {
        listOf(true, false).forEach { touchBeforeWake ->
            val h = virtualHarness(source = "touch")
            try {
                ready(h, PresenceModeSources.TOUCH)
                h.now.set(1_000L)
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                val offGen = checkNotNull(h.screen.currentOffGeneration())
                h.now.set(5_000L)
                if (touchBeforeWake) {
                    assertTrue(h.controller.noteTouchForTest(5_000L, offGen))
                    h.settle()
                    assertTrue("suppression records manual off while still dark", h.status().getBoolean("manual_suppression"))
                    h.wakeTap.fireTap()
                    h.settle()
                } else {
                    h.wakeTap.fireTap()
                    h.settle()
                    assertTrue(h.controller.noteTouchForTest(5_000L, offGen))
                    h.settle()
                }
                assertFalse("touchBeforeWake=$touchBeforeWake: screen woke", h.screen.isIntendedOff())
                assertFalse("touchBeforeWake=$touchBeforeWake: manual suppression cleared on wake", h.status().getBoolean("manual_suppression"))
                h.at(5_000L + 29_999L)
                assertFalse("touchBeforeWake=$touchBeforeWake: stays on for the full delay", h.screen.isIntendedOff())
                h.at(5_000L + 30_000L)
                assertTrue("touchBeforeWake=$touchBeforeWake: sleeps at touch delay", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    @Test fun `owner on after a room light goes off during owner off starts a normal countdown in touch mode`() = runTest {
        val h = virtualHarness(source = "touch", roomLights = true)
        try {
            ready(h, PresenceModeSources.TOUCH)
            h.lit(edges = 0)
            assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
            h.now.set(1_000L)
            h.dark(edges = 0)
            assertTrue(h.status().getBoolean("manual_suppression"))
            h.at(10 * MINUTE)
            assertTrue(h.screen.isIntendedOff())
            assertEquals(WakeOutcome.WOKEN, h.screen.ensureOn())
            h.settle()
            assertFalse(h.screen.isIntendedOff())
            assertFalse(h.status().getBoolean("manual_suppression"))
            h.at(10 * MINUTE + 29_999L)
            assertFalse(h.screen.isIntendedOff())
            h.at(10 * MINUTE + 30_000L)
            assertTrue(h.screen.isIntendedOff())
        } finally { h.closeWithVirtualTime(::runCurrent) }
    }

    @Test fun `wake after owner off starts a normal countdown in Home Assistant mode for On and both touch orders`() = runTest {
        listOf("owner_on", "touch_before_wake", "wake_before_touch").forEach { wakeKind ->
            val h = virtualHarness(source = "home_assistant")
            try {
                val request = h.start()
                h.offer(aggregate(request, 0L, HaPresenceValue.ON))
                h.await { h.status().getString("phase") == "live" }
                h.now.set(1_000L)
                assertEquals(SleepOutcome.APPLIED, h.screen.sleep())
                val offGen = checkNotNull(h.screen.currentOffGeneration())
                h.now.set(2_000L)
                h.offer(aggregate(request, 1L, HaPresenceValue.OFF))
                h.settle()
                assertTrue("$wakeKind: suppression active during manual off", h.status().getBoolean("manual_suppression"))
                h.now.set(10_000L)
                when (wakeKind) {
                    "owner_on" -> {
                        assertEquals(WakeOutcome.WOKEN, h.screen.ensureOn())
                        h.settle()
                    }
                    "touch_before_wake" -> {
                        assertTrue(h.controller.noteTouchForTest(10_000L, offGen))
                        h.settle()
                        h.wakeTap.fireTap()
                        h.settle()
                    }
                    "wake_before_touch" -> {
                        h.wakeTap.fireTap()
                        h.settle()
                        assertTrue(h.controller.noteTouchForTest(10_000L, offGen))
                        h.settle()
                    }
                }
                assertFalse("$wakeKind: screen woke", h.screen.isIntendedOff())
                assertFalse("$wakeKind: manual suppression cleared on wake", h.status().getBoolean("manual_suppression"))
                h.at(10_000L + MIN_AUTO_SLEEP_LEASE_MS - 1L)
                assertFalse("$wakeKind: stays on for the full learned lease", h.screen.isIntendedOff())
                h.at(10_000L + MIN_AUTO_SLEEP_LEASE_MS)
                assertTrue("$wakeKind: sleeps at the end of the learned lease", h.screen.isIntendedOff())
            } finally { h.closeWithVirtualTime(::runCurrent) }
        }
    }

    private fun TestScope.virtualHarness(
        enabled: Boolean = true,
        source: String = "home_assistant",
        inheritedDark: Boolean = false,
        wakeTapAvailable: Boolean = true,
        roomLights: Boolean = false,
        lightsBindAtOnce: Boolean = false,
    ) = Harness(this, StandardTestDispatcher(testScheduler), enabled = enabled, source = source,
        drive = { runCurrent() }, inheritedDark = inheritedDark,
        wakeTapAvailable = wakeTapAvailable, roomLights = roomLights, lightsBindAtOnce = lightsBindAtOnce)

    private class Harness(
        scopeOverride: CoroutineScope? = null,
        workerDispatcher: CoroutineDispatcher = Dispatchers.Default,
        enabled: Boolean = true,
        source: String = "home_assistant",
        val learning: FakeLearning = FakeLearning(),
        wakeTapAvailable: Boolean = true,
        history: suspend (Long, Long) -> HaPresenceSelectedHistory = { _, _ ->
            error("history unavailable")
        },
        private val drive: (() -> Unit)? = null,
        /** The backlight a replaced process left powered off; bl_power then follows the actuator. */
        inheritedDark: Boolean = false,
        trackBacklightPower: Boolean = inheritedDark,
        roomLights: Boolean = false,
        /** The room-light owner answers its binding at once, as the real one does, inside the controller's construction. */
        lightsBindAtOnce: Boolean = false,
    ) : AutoCloseable {
        val now = AtomicLong()
        val wallNow = AtomicLong()
        val scope = scopeOverride ?: CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val wakeTap = FakeWakeTap(canArm = wakeTapAvailable)
        val backlight = FakeBacklight()
        private val daemonReplies = java.util.concurrent.ConcurrentHashMap(
            mapOf("SCREEN OFF" to "OK", "SCREEN ON" to "OK", "BLPOWER" to if (inheritedDark) "4" else "0"),
        )
        val screen = ScreenController(
            backlight, FakeScreenPower(), FakeRootShell(),
            FakeDaemon(daemonReplies, onSend = { command ->
                if (trackBacklightPower) when (command) {
                    "SCREEN OFF" -> daemonReplies["BLPOWER"] = "4"
                    "SCREEN ON" -> if (daemonReplies["SCREEN ON"] == "OK") daemonReplies["BLPOWER"] = "0"
                }
            }),
            wakeTap, ScreenOff.DAEMON_BLPOWER,
        )
        fun backlightPowered() = daemonReplies["BLPOWER"] == "0"
        /** While refused, no wake lights the backlight: the helper says no and bl_power stays off. */
        fun refuseWakes(refuse: Boolean) { daemonReplies["SCREEN ON"] = if (refuse) "ERR" else "OK" }
        val requests = CopyOnWriteArrayList<HaPresenceRequest>()
        val screenChanges = CopyOnWriteArrayList<Boolean>()
        val managerClosed = AtomicBoolean()
        val managerRefreshes = AtomicLong()
        private val enabledState = AtomicBoolean(enabled)
        private val touchDelaySeconds = java.util.concurrent.atomic.AtomicInteger(30)
        val sourceSetting = java.util.concurrent.atomic.AtomicReference(source)
        private val haUrl = java.util.concurrent.atomic.AtomicReference("https://ha")
        private val haArea = java.util.concurrent.atomic.AtomicReference("")
        private val roomLightsState = AtomicBoolean(roomLights)
        private lateinit var aggregateOffer: (HaPresenceAggregate) -> Boolean
        private lateinit var lightsOffer: (HaRoomLightSnapshot) -> Boolean
        private val lightGeneration = AtomicLong()
        val roomLightRefreshes = AtomicLong()
        val controller = AutoSleepController(
            scope = scope,
            screen = screen,
            configuration = { AutoSleepRuntimeConfig(enabledState.get(), haUrl.get(), haArea.get(), source = sourceSetting.get(),
                touchDelaySeconds = touchDelaySeconds.get(), roomLights = roomLightsState.get()) },
            learning = learning,
            onScreenChanged = screenChanges::add,
            elapsedRealtime = now::get,
            epochMillis = wallNow::get,
            workerDispatcher = workerDispatcher,
            sourceManagerFactory = { offer ->
                aggregateOffer = offer
                AutoSleepManagerHandle(
                    configure = requests::add,
                    close = { managerClosed.set(true) },
                    refresh = { managerRefreshes.incrementAndGet() },
                    history = history,
                )
            },
            roomLightsFactory = { offer ->
                lightsOffer = offer
                if (lightsBindAtOnce) check(offer(HaRoomLightSnapshot())) { "the startup snapshot was refused" }
                AutoSleepRoomLightsHandle(refresh = { roomLightRefreshes.incrementAndGet() })
            },
        )

        init {
            screen.onWakeCompleted = controller::noteScreenWoken
            screen.onWakeByTap = { it?.let(controller::noteTapWake) }
        }

        fun start(): HaPresenceRequest {
            assertTrue(controller.start())
            return awaitRequest(1)
        }

        fun prepareAutomaticSleep(): HaPresenceRequest {
            val request = start()
            offer(aggregate(request, 0L, HaPresenceValue.OFF))
            await { status().getString("phase") == "live" }
            now.set(15 * MINUTE)
            controller.advanceToForTest(now.get())
            await { screen.isIntendedOff() }
            return request
        }

        fun sleepAutomatically(): AutomaticOffEpoch {
            prepareAutomaticSleep()
            return AutomaticOffEpoch(checkNotNull(screen.currentOffGeneration()))
        }

        fun offer(value: HaPresenceAggregate): Boolean = aggregateOffer(value)

        /**
         * A room-light snapshot as the stream hands it over; [edges] is its monotonic count of live off-to-on, and a
         * new edge is observed now, as the stream stamps it.
         */
        fun lights(states: Map<String, HaPresenceValue?>, edges: Long, live: Boolean = true): Boolean {
            if (edges > lastEdges) { lastEdges = edges; lastEdgeOrder = PanelEventOrder.next() }
            return lightsOffer(HaRoomLightSnapshot(lightGeneration.incrementAndGet(), states.keys,
                states.filterValues { it != null }.mapValues { it.value!! }, live, edges, lastEdgeOrder))
        }
        private var lastEdges = 0L
        private var lastEdgeOrder = 0L

        /** Hands Auto sleep a snapshot exactly as a stream produced it. */
        fun deliver(snapshot: HaRoomLightSnapshot): Boolean = lightsOffer(snapshot)

        fun setRoomLights(on: Boolean) {
            roomLightsState.set(on)
            controller.refresh()
        }
        fun status() = JSONObject(controller.statusJson())
        fun setEnabled(enabled: Boolean) {
            enabledState.set(enabled)
            controller.refresh()
        }

        fun setTouchDelaySeconds(seconds: Int) {
            touchDelaySeconds.set(seconds)
            controller.refresh()
        }

        /** A real change of where presence comes from: another Home Assistant or another Area. */
        fun moveTo(url: String = haUrl.get(), area: String = haArea.get()) {
            haUrl.set(url)
            haArea.set(area)
            controller.refresh()
        }

        fun awaitRequest(count: Int): HaPresenceRequest {
            await { requests.size >= count }
            return requests[count - 1]
        }

        /** Runs everything queued on the virtual scheduler; the settle point before a negative assertion. */
        fun settle() = checkNotNull(drive) { "settle() needs a virtual-time harness" }()

        fun await(condition: () -> Boolean) {
            drive?.let {
                it()
                check(condition()) { "condition did not settle; status=${controller.statusJson()}" }
                return
            }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!condition()) {
                if (System.nanoTime() >= deadline) error("condition did not settle; status=${controller.statusJson()}")
                Thread.sleep(2L)
            }
        }

        fun closeWithVirtualTime(runOwner: () -> Unit) {
            val closeResult = AtomicBoolean()
            val closer = Thread { closeResult.set(controller.closeAndJoin(2_000L)) }.apply { start() }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (closer.isAlive && System.nanoTime() < deadline) {
                runOwner()
                Thread.yield()
            }
            closer.join(2_000L)
            assertTrue(closeResult.get())
        }

        override fun close() {
            controller.closeAndJoin(2_000L)
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    /** With a [store], the controller's lease, gaps and flushes go to the real learning store. */
    private class FakeLearning(
        private val persistCorrections: Boolean = false,
        private val store: AutoSleepLearningStore? = null,
    ) : AutoSleepLearning {
        private var savedLeaseMs = MIN_AUTO_SLEEP_LEASE_MS
        var restoredLeaseMs: Long? = null
        val corrections = CopyOnWriteArrayList<Long>()
        val events = CopyOnWriteArrayList<String>()
        val flushed = AtomicBoolean()
        override fun learnedLease(partition: String, baseLeaseMs: Long) = store?.learnedLease(partition, baseLeaseMs)
            ?: AutoSleepLearnedLease(baseLeaseMs.coerceAtLeast(savedLeaseMs), 0, 0, savedLeaseMs)
        override fun recordGap(partition: String, evidence: AutoSleepLocalEvidence, gapMs: Long) {
            events += "gap"
            store?.recordGap(partition, evidence, gapMs)
        }
        override fun recordCorrection(partition: String, floorMs: Long) {
            corrections += floorMs
            if (persistCorrections) savedLeaseMs = floorMs
            events += "correction"
        }
        override fun flush() { events += "flush"; flushed.set(true); store?.flush() }
        override fun adoptRestoredRecord() {
            restoredLeaseMs?.let { savedLeaseMs = it }
        }
    }

    companion object {
        private const val SOURCE = "binary_sensor.presence"
        private const val PANEL_PARTITION = "panel_proximity|v1"
        private const val TODAY = 20_000L * 24L * 60L * 60_000L
        private const val OTHER_SOURCE = "binary_sensor.kitchen_motion"
        private const val MINUTE = 60_000L
        private const val DAY = 24L * 60L * MINUTE
        private const val HOUR = 60L * MINUTE
        private const val LAMP = "light.kitchen_ceiling"
        private const val DESK = "light.desk"
        private val LIGHT_OWNER = io.panelassistant.android.HaAuthOwner("https://ha.example", "refresh", "client", "")

        private fun lightState(state: String, observedAt: Long = 1_000L) = JSONObject()
            .put("entity_id", LAMP).put("state", state)
            .put("last_updated", java.time.Instant.ofEpochMilli(observedAt).toString())
            .put("attributes", JSONObject())

        private fun aggregate(
            request: HaPresenceRequest,
            revision: Long,
            state: HaPresenceValue,
            manager: Long = 1L,
            feed: Long = 1L,
            marker: HaPresenceActivityMarker? = null,
            phase: HaPresencePhase = HaPresencePhase.LIVE,
            hydrated: Boolean = true,
            detail: String = "",
            sources: Set<String> = setOf(SOURCE),
        ) = HaPresenceAggregate(
            controllerEpoch = request.controllerEpoch,
            managerGeneration = manager,
            feedGeneration = feed,
            feedRevision = revision,
            phase = phase,
            detail = detail,
            finalStates = sources.associateWith { state },
            hydrated = hydrated,
            selectedEntityIds = sources,
            learnedLeaseMs = MIN_AUTO_SLEEP_LEASE_MS,
            activityMarker = marker,
        )
    }
}
