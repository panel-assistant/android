package io.panelassistant.android.panelassistant

import io.panelassistant.android.BuildConfig
import io.panelassistant.android.Config
import io.panelassistant.android.HaAuthOwner
import io.panelassistant.android.ServedEntityFilterResult
import io.panelassistant.android.ServedEntityFilterStatus
import io.panelassistant.android.commitDashboardEntitySubscription
import io.panelassistant.android.commitServedEntityFilter
import io.panelassistant.android.dashboard.EntityFilterProtocol
import io.panelassistant.android.dashboardEntityFilterIds
import io.panelassistant.android.dashboardEntityTargetKey
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.prepareDashboardEntityInstance
import io.panelassistant.android.releaseServedEntityFilter
import io.panelassistant.android.sensors.HaApiSession
import io.panelassistant.android.sensors.HaApiSessionProvider
import io.panelassistant.android.servedEntityFilterState
import io.panelassistant.android.setHaConnection
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PanelAssistantEntityFilterRecoveryTest {
    @Test fun validatedHelloWithoutTheGrantKeepsServerAuthority() = runTest {
        val fixture = Fixture()
        val socket = Socket()
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(socket))
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()

            val reloaded = Config(fixture.preferences.instance)
            assertEquals(before, reloaded.dashboardEntityBackupState())
            assertNotNull(reloaded.servedEntityFilterState())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
            assertFalse(socket.closed)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun defaultNullRecoveryLeavesTheExistingAuthorityUntouched() = runTest {
        val fixture = Fixture()
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(Socket()), recovery = null)
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(before, fixture.config.dashboardEntityBackupState())
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun anUnvalidatedAcceptedConnectionCannotReleaseAuthority() = runTest {
        val fixture = Fixture()
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(Socket()), onConnection = { false })
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(before, fixture.config.dashboardEntityBackupState())
            assertFalse(owner.status.phase == PanelAssistantTransportPhase.CONNECTED)
        } finally { owner.close(); runCurrent() }
    }

    @Test fun anOrdinaryGrantedSocketLossAndLongSilenceKeepServerAuthority() = runTest {
        val fixture = Fixture()
        val socket = Socket(granted = true)
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(socket))
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(PanelAssistantTransportPhase.CONNECTED, owner.status.phase)
            socket.incoming.close(IOException("network lost"))
            runCurrent()
            fixture.clock.set(DAY * 3)
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(before, fixture.config.dashboardEntityBackupState())
        } finally { owner.close(); runCurrent() }
    }

    @Test fun positiveUnknownAnswersUseThePackagedRecoveryPolicyAtTheBoundary() = runTest {
        val fixture = Fixture()
        val first = Socket(code = "unknown_command")
        val second = Socket(code = "unknown_command")
        val owner = owner(fixture, listOf(first, second))
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(1, first.helloCount)
            assertTrue(fixture.config.servedEntityFilterState() != null)
            fixture.clock.set(DAY)
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(1, second.helloCount)
            fixture.assertAfterRecoverySignal()
        } finally { owner.close(); runCurrent() }
    }

    @Test fun aFailedAttemptCannotBridgeTwoUnknownAnswersAcrossADay() = runTest {
        val fixture = Fixture()
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(Socket(code = "unknown_command"), IOException("unanswered"), Socket(code = "unknown_command")))
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            fixture.clock.set(DAY / 2)
            advanceTimeBy(1_001)
            runCurrent()
            fixture.clock.set(DAY * 3)
            advanceTimeBy(2_001)
            runCurrent()
            assertEquals(before, fixture.config.dashboardEntityBackupState())
        } finally { owner.close(); runCurrent() }
    }

    @Test fun stoppingAndReplacingDemandCannotCreditOffTime() = runTest {
        val fixture = Fixture()
        val before = fixture.config.dashboardEntityBackupState()
        val owner = owner(fixture, listOf(Socket(code = "unknown_command"), Socket(code = "unknown_command")))
        try {
            owner.replaceDemand(DEMAND)
            runCurrent()
            owner.replaceDemand(null)
            runCurrent()
            fixture.clock.set(DAY * 10)
            owner.replaceDemand(DEMAND)
            runCurrent()
            assertEquals(before, fixture.config.dashboardEntityBackupState())
        } finally { owner.close(); runCurrent() }
    }

    @Test fun clockCreditIsBoundedByTheExact24HourBoundary() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY - 1)
        assertNull(fixture.unknown())
        assertTrue(fixture.config.servedEntityFilterState() != null)
        fixture.clock.incrementAndGet()
        assertEquals(ServedEntityFilterStatus.APPLIED, fixture.unknown()?.status)
        assertNull(fixture.config.servedEntityFilterState())
        assertEquals(if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) emptyList() else WANTED, fixture.config.dashboardEntityFilterIds)
    }

    @Test fun failureAndOffPausesPreserveOnlyPreviouslyAnsweredRunningCredit() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY / 2)
        fixture.unknown()
        fixture.recovery.pause()
        fixture.clock.set(DAY * 100)
        fixture.unknown()
        assertTrue(fixture.config.servedEntityFilterState() != null)
        fixture.clock.addAndGet(DAY / 2 - 1)
        fixture.unknown()
        assertTrue(fixture.config.servedEntityFilterState() != null)
        fixture.clock.incrementAndGet()
        assertEquals(ServedEntityFilterStatus.APPLIED, fixture.unknown()?.status)
    }

    @Test fun aSupportedHelloResetsTheUnknownSequenceRatherThanPausingIt() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY - 1)
        fixture.unknown()
        fixture.recovery.accepted(fixture.attempt(), listOf(PanelAssistantEntityFilterManagement.CAPABILITY))
        fixture.unknown()
        fixture.clock.addAndGet(2)
        fixture.unknown()
        assertTrue(fixture.config.servedEntityFilterState() != null)
        fixture.clock.addAndGet(DAY - 2)
        assertEquals(ServedEntityFilterStatus.APPLIED, fixture.unknown()?.status)
    }

    @Test fun anotherPositiveRefusalHasNoUnknownTimeCredit() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY)
        fixture.recovery.refused(fixture.attempt(), "unknown_panel")
        fixture.clock.set(DAY * 5)
        fixture.unknown()
        assertTrue(fixture.config.servedEntityFilterState() != null)
    }

    @Test fun failedDurableRecoveryKeepsTheOldAuthorityAndCanRetry() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY)
        val before = fixture.config.dashboardEntityBackupState()
        fixture.preferences.commitsSucceed.set(false)
        assertEquals(ServedEntityFilterStatus.PERSIST_FAILED, fixture.unknown()?.status)
        assertEquals(before, fixture.config.dashboardEntityBackupState())
        fixture.preferences.commitsSucceed.set(true)
        fixture.clock.incrementAndGet()
        assertEquals(ServedEntityFilterStatus.APPLIED, fixture.unknown()?.status)
        assertNull(fixture.config.servedEntityFilterState())
    }

    @Test fun retiringTheAttemptWhileTheWriterWaitsCannotPublishARelease() {
        val fixture = Fixture()
        fixture.unknown()
        fixture.clock.set(DAY)
        val admitted = AtomicBoolean(true)
        val attempt = fixture.recovery.capture(ORIGIN, admitted::get)
        val before = fixture.config.dashboardEntityBackupState()
        val worker = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor { task -> Thread(task, "filter-recovery-commit").also(worker::set) }
        try {
            val result = fixture.config.synchronizedTransaction {
                val pending = executor.submit<ServedEntityFilterResult?> { fixture.recovery.refused(attempt, "unknown_command") }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (worker.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1))
                }
                assertEquals(Thread.State.BLOCKED, worker.get()?.state)
                admitted.set(false)
                pending
            }.get(5, TimeUnit.SECONDS)
            assertEquals(ServedEntityFilterStatus.EXPIRED, result?.status)
            assertEquals(before, fixture.config.dashboardEntityBackupState())
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
        }
    }

    @Test fun anActualInstanceChangeCannotImportTheOldAcceptedBaseline() {
        val fixture = Fixture()
        val old = fixture.attempt()
        fixture.recovery.refused(old, "unknown_command")
        assertTrue(fixture.config.setHaConnection(OTHER_ORIGIN, ""))
        assertEquals("other-instance", fixture.config.prepareDashboardEntityInstance(OTHER_ORIGIN, "/office", "other-instance"))
        val localIds = listOf("sensor.other")
        assertEquals(!BuildConfig.ENTITY_FILTER_CENTRAL_ONLY,
            fixture.config.commitDashboardEntitySubscription(true, localIds, applied = true))
        val expectedIds = if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) emptyList() else localIds
        assertEquals(expectedIds, fixture.config.dashboardEntityFilterIds)
        val replacement = fixture.config.dashboardEntityBackupState()
        fixture.clock.set(DAY)
        assertEquals(ServedEntityFilterStatus.STALE_INSTANCE, fixture.recovery.refused(old, "unknown_command")?.status)
        assertEquals(replacement, fixture.config.dashboardEntityBackupState())
        assertEquals(expectedIds, fixture.config.dashboardEntityFilterIds)
        assertNull(fixture.config.servedEntityFilterState())
    }

    @Test fun retiredOrUnboundAttemptAnswersHaveNoEffect() {
        val fixture = Fixture()
        val admitted = AtomicBoolean(true)
        val attempt = fixture.recovery.capture(ORIGIN, admitted::get)
        val before = fixture.config.dashboardEntityBackupState()
        admitted.set(false)
        fixture.clock.set(DAY * 100)
        assertNull(fixture.recovery.accepted(attempt, emptyList()))
        assertNull(fixture.recovery.refused(attempt, "unknown_command"))
        assertNull(fixture.recovery.capture(OTHER_ORIGIN) { true })
        assertNull(fixture.recovery.accepted(null, emptyList()))
        assertEquals(before, fixture.config.dashboardEntityBackupState())
    }

    private class Fixture {
        val clock = AtomicLong()
        val preferences = fakePreferences(initial = mapOf("ha_url" to ORIGIN, "home_dashboard" to "/office",
            "dashboard_entity_learning" to true))
        val config = Config(preferences.instance)
        val recovery = PanelAssistantEntityFilterRecovery(config, { instance, origin, admit ->
            config.releaseServedEntityFilter(instance, origin, admit)
        }, clock::get)

        init {
            assertEquals(INSTANCE, config.prepareDashboardEntityInstance(ORIGIN, "/office", INSTANCE))
            assertEquals(ServedEntityFilterStatus.APPLIED,
                config.commitServedEntityFilter(INSTANCE, IDS, EntityFilterProtocol.hash(IDS),
                    expectedFirstTarget = config.dashboardEntityTargetKey).status)
            val narrowed = config.commitServedEntityFilter(INSTANCE, WANTED, EntityFilterProtocol.hash(WANTED))
            assertEquals(ServedEntityFilterStatus.APPLIED, narrowed.status)
            assertTrue(narrowed.pending)
        }

        fun assertAfterRecoverySignal() {
            val reloaded = Config(preferences.instance)
            val stored = reloaded.servedEntityFilterState()
            if (BuildConfig.ENTITY_FILTER_CENTRAL_ONLY) {
                assertEquals(IDS, stored?.embodiedIds)
                assertEquals(WANTED, stored?.wantedIds)
                assertEquals(IDS, reloaded.dashboardEntityFilterIds)
            } else {
                assertNull(stored)
                assertEquals(WANTED, reloaded.dashboardEntityFilterIds)
            }
        }

        fun attempt() = requireNotNull(recovery.capture(ORIGIN) { true })
        fun unknown() = recovery.refused(attempt(), "unknown_command")
    }

    private fun TestScope.owner(
        fixture: Fixture,
        script: List<Any>,
        recovery: PanelAssistantEntityFilterRecovery? = fixture.recovery,
        onConnection: () -> Boolean = { true },
    ): PanelAssistantTransportOwner {
        val remaining = script.toMutableList()
        return PanelAssistantTransportOwner(backgroundScope,
            HaApiSessionProvider { HaApiSession(ORIGIN, "token", owner = CREDENTIAL) },
            PanelAssistantTransportConnector { _, _ ->
                val next = remaining.removeFirstOrNull() ?: IOException("unreachable")
                if (next is Exception) throw next
                next as Socket
            },
            workerDispatcher = StandardTestDispatcher(testScheduler), monotonicMillis = fixture.clock::get,
            jitter = { 0 }, backoffBaseMs = 1_000, slowRetryMs = 1_000, warmupWindowMs = 0,
            log = {}, observeForHello = { true }, onConnection = { _, _, _ -> onConnection() },
            filterReporter = PanelAssistantFilterReporter(), filterRecovery = recovery)
    }

    private class Socket(private val granted: Boolean = false, private val code: String? = null) : PanelAssistantTransportConnection {
        val incoming = Channel<String>(Channel.UNLIMITED)
        var closed = false
        var helloCount = 0
            private set
        override suspend fun send(text: String) {
            val frame = JSONObject(text)
            if (frame.getString("type") == "panel_assistant/hello") {
                helloCount++
                val reply = JSONObject().put("id", frame.getLong("id")).put("type", "result").put("success", code == null)
                if (code != null) reply.put("error", JSONObject().put("code", code))
                else reply.put("result", JSONObject().put("protocol", 5).put("session", "session")
                    .put("capabilities", JSONArray(if (granted) listOf(PanelAssistantEntityFilterManagement.CAPABILITY) else emptyList<String>()))
                    .put("integration", JSONObject().put("version", "1.1.0-rc1")))
                incoming.send(reply.toString())
            } else if (frame.getString("type") == "ping") {
                incoming.send(JSONObject().put("type", "pong").put("id", frame.getLong("id")).toString())
            }
        }
        override suspend fun receive(timeoutMs: Long): String? = select {
            incoming.onReceive { it }
            onTimeout(timeoutMs) { null }
        }
        override suspend fun close() { closed = true; incoming.close() }
    }

    private companion object {
        const val ORIGIN = "http://ha.test"
        const val OTHER_ORIGIN = "http://other.test"
        const val INSTANCE = "recovery-instance"
        const val DAY = PanelAssistantEntityFilterRecovery.RELEASE_AFTER_MS
        val IDS = listOf("light.office", "sensor.office")
        val WANTED = listOf("sensor.office")
        val CREDENTIAL = HaAuthOwner(ORIGIN, "", "", "credential")
        val DEMAND = PanelAssistantTransportDemand(CREDENTIAL, PanelAssistantHelloIdentity("a".repeat(32), "1.1.0-rc1", 1))
    }
}
