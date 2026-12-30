package io.panelassistant.android.panelassistant

import io.panelassistant.android.Config
import io.panelassistant.android.HaConnectionRoutes
import io.panelassistant.android.haToken
import io.panelassistant.android.http.JdbcStatePersistence
import io.panelassistant.android.panelAssistantTransportDemand
import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.platform.HaTimePlatform
import io.panelassistant.android.platform.HaTimeWrite
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.setHaConnection
import io.panelassistant.android.setHaRefreshToken
import io.panelassistant.android.testsupport.scratchDirectory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

@OptIn(ExperimentalCoroutinesApi::class)
class PanelAssistantTimeSyncTest : PanelAssistantTransportOwnerFixtures() {
    @Test fun `accepted session corrects clock for response latency and verifies both device settings`() = runTest {
        val harness = connect()
        val read = harness.reads().single()
        assertEquals("time", read.getString("kind"))
        assertEquals("opaque-session", read.getString("session"))
        assertEquals(setOf("id", "type", "session", "kind"), read.keys().asSequence().toSet())
        advanceTimeBy(2_000)
        // HA stamped its reply half way through the measured round trip.
        harness.answer(read, time(epoch = EPOCH + 1_000))
        runCurrent()

        assertEquals(EPOCH + 2_000, harness.device.currentTimeMs())
        assertEquals(ZONE, harness.device.timeZone())
        assertEquals("in_sync", harness.status.last().state)
        assertEquals(0L, harness.status.last().offsetMs)
        assertFalse(harness.status.last().warning)
        harness.owner.close()
    }

    @Test fun `an uncorrected clock still lets the timezone converge and reports residual skew`() = runTest {
        val harness = connect()
        // A command acknowledgement alone cannot establish that Android moved its wall clock.
        harness.device.clockWrite = { HaTimeWrite.DIRECT }
        harness.answer(harness.reads().single(), time())
        runCurrent()

        val measured = harness.status.last()
        assertEquals("correction_failed", measured.state)
        assertEquals(-600_000L, measured.offsetMs)
        assertEquals(ZONE, measured.timeZone)
        assertTrue(measured.warning)
        assertTrue(harness.logs.single().contains("offset_ms=-600000"))
        harness.owner.close()
    }

    @Test fun `read refusal and timeout keep a measured warning until a fresh correction`() = runTest {
        val harness = connect()
        harness.device.clockWrite = { HaTimeWrite.UNAVAILABLE }
        harness.answer(harness.reads().single(), time())
        runCurrent()
        val measured = harness.status.last()
        assertTrue(measured.warning)

        advanceTimeBy(300_000)
        runCurrent()
        harness.refuse(harness.reads().last())
        runCurrent()
        val refused = harness.status.last()
        assertEquals("invalid_format", refused.failure)
        assertTrue(refused.warning)
        assertEquals(measured.offsetMs, refused.offsetMs)
        assertEquals(measured.timeZone, refused.timeZone)
        assertEquals(measured.haTimeZone, refused.haTimeZone)
        assertEquals(300_000L, refused.statusJson { testScheduler.currentTime }.getLong("age_ms"))

        advanceTimeBy(305_000)
        runCurrent()
        val timedOut = harness.status.last()
        assertEquals("timeout", timedOut.failure)
        assertTrue(timedOut.warning)
        assertEquals(measured.checkedAtMonotonicMs, timedOut.checkedAtMonotonicMs)

        harness.device.clockWrite = {
            harness.device.setObservedTime(it)
            HaTimeWrite.DIRECT
        }
        advanceTimeBy(300_000)
        runCurrent()
        harness.answer(harness.reads().last(), time(epoch = EPOCH + testScheduler.currentTime))
        runCurrent()
        val recovered = harness.status.last()
        assertEquals("in_sync", recovered.state)
        assertEquals(0L, recovered.offsetMs)
        assertFalse(recovered.warning)
        harness.owner.close()
    }

    @Test fun `disabled opening sends no time reads and opting out between writes prevents the second`() = runTest {
        var enabled = false
        val harness = connect { enabled }
        assertTrue(harness.reads().isEmpty())
        assertEquals("disabled", harness.status.last().state)

        enabled = true
        advanceTimeBy(5_000)
        runCurrent()
        harness.device.clockWrite = { epoch ->
            harness.device.setObservedTime(epoch)
            enabled = false
            HaTimeWrite.DIRECT
        }
        harness.answer(harness.reads().single(), time(epoch = EPOCH + 5_000))
        runCurrent()
        assertEquals(EPOCH + 5_000, harness.device.currentTimeMs())
        assertEquals("UTC", harness.device.timeZone())
        harness.owner.close()
    }

    @Test fun `old integrations are retried on cadence with a single recorded refusal`() = runTest {
        val harness = connect()
        harness.refuse(harness.reads().single())
        runCurrent()
        assertEquals("invalid_format", harness.status.last().failure)
        assertNull(harness.status.last().offsetMs)
        advanceTimeBy(299_999)
        runCurrent()
        assertEquals(1, harness.reads().size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, harness.reads().size)
        harness.refuse(harness.reads().last())
        runCurrent()

        assertEquals(1, harness.logs.size)
        assertEquals("UTC", harness.device.timeZone())
        assertEquals(EPOCH + 300_000 - 600_000, harness.device.currentTimeMs())
        harness.owner.close()
    }

    @Test fun `a timed out or retired session cannot apply its late reply`() = runTest {
        val harness = connect()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals("timeout", harness.status.last().failure)
        harness.answer(harness.reads().single(), time())
        runCurrent()
        assertEquals("UTC", harness.device.timeZone())

        advanceTimeBy(300_000)
        runCurrent()
        val outstanding = harness.reads().last()
        assertEquals(2, harness.reads().size)
        harness.connection.inbound.trySend(Ha.sessionClosed("entry_unloaded"))
        harness.answer(outstanding, time())
        runCurrent()
        assertTrue(harness.connection.closed)
        assertEquals("UTC", harness.device.timeZone())
        assertEquals(EPOCH + 305_000 - 600_000, harness.device.currentTimeMs())
        harness.owner.close()
    }

    @Test fun `malformed timestamps cannot set the Android clock or timezone`() = runTest {
        val harness = connect()
        harness.answer(harness.reads().single(), time().put("epoch_ms", EPOCH.toString()))
        runCurrent()
        assertEquals("invalid_sample", harness.status.last().state)
        assertEquals("UTC", harness.device.timeZone())
        assertEquals(EPOCH - 600_000, harness.device.currentTimeMs())
        harness.owner.close()
    }

    @Test fun `a timezone the panel does not support still lets the clock converge`() = runTest {
        val harness = connect()
        val unavailable = "Europe/UnknownCity"
        harness.answer(harness.reads().single(), time().put("time_zone", unavailable))
        runCurrent()
        val measured = harness.status.last()
        assertEquals("correction_failed", measured.state)
        assertEquals(0L, measured.offsetMs)
        assertEquals(unavailable, measured.haTimeZone)
        assertEquals("unavailable", measured.timeZoneWrite)
        assertEquals("UTC", harness.device.timeZone())
        assertEquals(EPOCH, harness.device.currentTimeMs())
        assertTrue(measured.warning)
        assertTrue(harness.logs.single().contains("timezone=unavailable"))
        harness.owner.close()
    }

    @Test fun `retiring the credential removes an old warning before another sample`() = runTest {
        val harness = connect()
        harness.device.clockWrite = { HaTimeWrite.UNAVAILABLE }
        harness.answer(harness.reads().single(), time())
        runCurrent()
        assertTrue(harness.status.last().warning)

        harness.owner.replaceDemand(null)
        assertEquals("waiting", harness.status.last().state)
        assertFalse(harness.status.last().warning)
        assertNull(harness.status.last().offsetMs)
        runCurrent()
        assertTrue(harness.connection.closed)
        assertEquals("waiting", harness.status.last().state)
        harness.owner.close()
    }

    @Test fun `a session retired as the clock is set changes neither the clock nor the timezone`() = runTest {
        val harness = connect()
        harness.device.beforeClockWrite = { harness.owner.replaceDemand(null) }
        harness.answer(harness.reads().single(), time())
        runCurrent()
        assertEquals(EPOCH - 600_000, harness.device.currentTimeMs())
        assertEquals("UTC", harness.device.timeZone())
        assertEquals("waiting", harness.status.last().state)
        harness.owner.close()
    }

    @Test fun `a new credential epoch for the same HA account retires a measured warning`() = runTest {
        val files = scratchDirectory("ha-time-warning-epoch").toFile()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val persistence = JdbcStatePersistence(files.resolve("panel.db"))
            val config = Config(SqliteStatePreferences(persistence, writer))
            assertTrue(config.applyBatch {
                check(config.setHaConnection(OWNER.url, "first-token"))
                config.setHaRefreshToken(OWNER.refreshToken)
            })
            val first = requireNotNull(config.panelAssistantTransportDemand(IDENTITY))
            val successor = FakeConnection(Ha.accepting())
            val harness = connect(config = config, successor = successor)
            harness.owner.use { owner ->
                harness.device.clockWrite = { HaTimeWrite.UNAVAILABLE }
                harness.answer(harness.reads().single(), time())
                runCurrent()
                assertTrue(harness.status.last().warning)

                assertTrue(config.applyBatch { check(config.setHaConnection(OWNER.url, "replacement-token")) })
                assertEquals("replacement-token", persistence.initialize()["ha_token"])
                val next = requireNotNull(config.panelAssistantTransportDemand(IDENTITY))
                assertEquals(first.credential, next.credential)
                assertEquals(first.routeEpoch + 1, next.routeEpoch)
                owner.replaceDemand(next)
                val retired = harness.status.last()

                runCurrent()
                assertTrue(harness.connection.closed)
                assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
                harness.refuse(harness.reads(successor).single(), successor)
                runCurrent()
                val refused = harness.status.last()
                assertEquals("invalid_format", refused.failure)
                assertFalse("a failed successor read must not reuse the old demand's warning", refused.warning)
                assertNull(refused.checkedAtMonotonicMs)
                assertFalse("warning must clear when the old demand retires", retired.warning)
                assertNull(retired.offsetMs)
            }
        } finally {
            writer.shutdownNow()
            files.deleteRecursively()
        }
    }

    @Test fun `the clock sample is advanced at the write boundary and expires if delayed further`() = runTest {
        var launchDelay = 4_000L
        val harness = connect()
        harness.device.beforeClockWrite = { advanceTimeBy(launchDelay) }
        harness.answer(harness.reads().single(), time())
        runCurrent()
        assertEquals(EPOCH + launchDelay, harness.device.currentTimeMs())
        assertEquals(0L, harness.status.last().offsetMs)

        advanceTimeBy(300_000)
        runCurrent()
        launchDelay = 16_000L
        harness.device.setObservedTime(EPOCH)
        val sent = testScheduler.currentTime
        harness.answer(harness.reads().last(), time(EPOCH + sent))
        runCurrent()
        assertEquals(EPOCH + launchDelay, harness.device.currentTimeMs())
        assertEquals("skipped", harness.status.last().timeWrite)
        harness.owner.close()
    }

    private fun TestScope.connect(
        config: Config? = null,
        successor: FakeConnection? = null,
        enabled: () -> Boolean = { true },
    ): TimeHarness {
        val requests = PanelAssistantSessionRequests(offer = { null })
        val connection = FakeConnection(Ha.accepting())
        val device = DeviceTime { testScheduler.currentTime }
        val status = mutableListOf<HaTimeSyncSnapshot>()
        val logs = mutableListOf<String>()
        val sync = PanelAssistantTimeSync(requests, device, enabled, { testScheduler.currentTime }, status::add, logs::add)
        val owner = PanelAssistantTransportOwner(
            scope = backgroundScope,
            auth = HaApiSessionProvider {
                if (config == null) HaApiSession(OWNER.url, "token", owner = OWNER)
                else {
                    val route = HaConnectionRoutes.current(config)
                    HaApiSession(route.url, config.haToken, owner = route.owner, route = route)
                }
            },
            connector = FakeConnector(this, listOfNotNull<Any>(connection, successor).toMutableList(), null, null),
            workerDispatcher = StandardTestDispatcher(testScheduler),
            monotonicMillis = { testScheduler.currentTime },
            jitter = { 0 },
            observeForHello = { true },
            requests = requests,
            timeSync = sync,
            log = {},
        )
        owner.replaceDemand(config?.let { requireNotNull(it.panelAssistantTransportDemand(IDENTITY)) } ?: DEMAND)
        runCurrent()
        return TimeHarness(owner, connection, device, status, logs)
    }

    private class TimeHarness(
        val owner: PanelAssistantTransportOwner,
        val connection: FakeConnection,
        val device: DeviceTime,
        val status: List<HaTimeSyncSnapshot>,
        val logs: List<String>,
    ) {
        fun reads(socket: FakeConnection = connection) =
            socket.sent.map(::JSONObject).filter { it.getString("type") == "panel_assistant/ha_read" }

        fun answer(read: JSONObject, result: JSONObject) {
            connection.inbound.trySend(JSONObject().put("id", read.getLong("id")).put("type", "result")
                .put("success", true).put("result", result).toString())
        }

        fun refuse(read: JSONObject, socket: FakeConnection = connection) {
            socket.inbound.trySend(JSONObject().put("id", read.getLong("id")).put("type", "result")
                .put("success", false).put("error", JSONObject().put("code", "invalid_format")).toString())
        }
    }

    private class DeviceTime(private val elapsed: () -> Long) : HaTimePlatform {
        private var base = EPOCH - 600_000
        private var zone = "UTC"
        var beforeClockWrite: () -> Unit = {}
        var clockWrite: (Long) -> HaTimeWrite = { epoch ->
            setObservedTime(epoch)
            HaTimeWrite.DIRECT
        }

        fun setObservedTime(epoch: Long) {
            base = epoch - elapsed()
        }

        override fun currentTimeMs() = base + elapsed()
        override fun timeZone() = zone
        override fun supportsTimeZone(zone: String) = zone == ZONE || zone == "UTC"

        override fun setTime(epochAtWrite: () -> Long?): HaTimeWrite {
            beforeClockWrite()
            return epochAtWrite()?.let(clockWrite) ?: HaTimeWrite.SKIPPED
        }

        override fun setTimeZone(zone: String, admit: () -> Boolean): HaTimeWrite {
            if (!admit()) return HaTimeWrite.SKIPPED
            this.zone = zone
            return HaTimeWrite.DIRECT
        }
    }

    private fun time(epoch: Long = EPOCH) = JSONObject().put("epoch_ms", epoch).put("time_zone", ZONE)

    private companion object {
        const val EPOCH = 1_800_000_000_000L
        const val ZONE = "Europe/London"
    }
}
