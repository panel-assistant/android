package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.EzspSerialMode
import io.panelassistant.android.platform.HelperEzspJoinReply
import io.panelassistant.android.platform.HelperEzspJoinState
import io.panelassistant.android.platform.HelperEzspState
import io.panelassistant.android.platform.HelperEzspStatus
import io.panelassistant.android.platform.HelperEzspStatusRead
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** A clock the join's waits advance by sleeping; nothing really waits. */
internal class JoinTestClock(var now: Long = 0L) : ZigbeeJoinClock {
    val sleeps = mutableListOf<Long>()
    override fun nowMs() = now
    override fun wallMs() = WALL
    override fun sleep(ms: Long) { sleeps += ms; now += ms }

    companion object {
        const val WALL = 1_797_175_016_000L
    }
}

/**
 * Explicit Request join over native zero-flash EZSP (`EZSPJOIN` + polled `EZSPSTATUS`).
 */
class ZigbeeJoinAttemptTest {
    private val seq = JoinTestClock.WALL

    private class NativeEzspDaemon(
        private val pollStatus: (Int) -> HelperEzspStatus? = {
            HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joinState = HelperEzspJoinState.NO_NETWORK, joinSeq = 1L)
        },
        var startOk: Boolean = true,
        var joinStateReply: String? = "searching",
        var initiallyRunning: Boolean = true,
    ) : Daemon by FakeDaemon() {
        var joinCalls = 0
        var statusPolls = 0
        var stopCalls = 0

        override fun ezspStatusRead(): HelperEzspStatusRead {
            val st = if (joinCalls == 0) {
                HelperEzspStatus(
                    if (initiallyRunning) HelperEzspState.RUNNING else HelperEzspState.STOPPED,
                    mode = if (initiallyRunning) "115200_XON" else null,
                    ezspVersion = 14,
                    joinState = HelperEzspJoinState.IDLE,
                )
            } else {
                pollStatus(statusPolls++)
            }
            return st?.let(HelperEzspStatusRead::Read) ?: HelperEzspStatusRead.Unavailable()
        }

        override fun ezspStart(mode: EzspSerialMode): HelperEzspStatus? =
            if (startOk) HelperEzspStatus(HelperEzspState.RUNNING, mode = mode.wireValue, ezspVersion = 14, joinState = HelperEzspJoinState.IDLE)
            else HelperEzspStatus(HelperEzspState.RADIO_UNRESPONSIVE)

        override fun ezspJoin(): HelperEzspJoinReply? {
            joinCalls++
            val state = joinStateReply ?: return null
            return if (state == "searching") HelperEzspJoinReply("searching", joinCalls.toLong())
            else HelperEzspJoinReply(state, 0L)
        }

        override fun ezspStop(): Boolean {
            stopCalls++
            return true
        }
    }

    private fun controller(
        daemon: Daemon,
        clock: JoinTestClock = JoinTestClock(),
        observeLater: (Runnable) -> Unit = { it.run() },
    ) = ZigbeeController(
        fakeProfile(ezspMode = EzspSerialMode.MODE_115200_XON),
        FakeRootShell(),
        daemon,
        clock,
        observeLater,
    )

    private fun ZigbeeController.join(stillWanted: () -> Boolean = { true }) =
        reconcile(true, requestJoin = true, joinStillWanted = stillWanted)

    @Test fun nativeJoinTransitionsFromSearchingToJoinedWithNetworkLabel() {
        val clock = JoinTestClock()
        var seenSearching: ZigbeeJoinAttempt? = null
        lateinit var ctrl: ZigbeeController
        val daemon = NativeEzspDaemon(pollStatus = { n ->
            if (n == 0) {
                seenSearching = ctrl.lastJoin
                HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joined = false, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 1L)
            } else {
                HelperEzspStatus(
                    HelperEzspState.RUNNING,
                    ezspVersion = 14,
                    joined = true,
                    role = "router",
                    panId = "0x2345",
                    extendedPanId = "0807060504030203",
                    channel = 20,
                    nodeId = "0x4567",
                    joinState = HelperEzspJoinState.JOINED,
                    joinSeq = 1L,
                )
            }
        })
        ctrl = controller(daemon, clock)
        assertTrue(ctrl.join())
        assertEquals(1, daemon.joinCalls)
        assertEquals(ZigbeeJoinOutcome.SEARCHING, seenSearching?.outcome)
        assertEquals(ZigbeeJoinOutcome.JOINED, ctrl.lastJoin?.outcome)
        assertEquals("2345/20", ctrl.lastJoin?.network)
        assertEquals(true, ctrl.lastJoin?.gatewayReady)
        assertEquals(true, ctrl.lastJoin?.received)
    }

    @Test fun noNetworkUnsupportedNcpAndRadioLossEndSearchWithoutNetwork() {
        for (terminal in listOf(
            HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joinState = HelperEzspJoinState.NO_NETWORK, joinSeq = 1L),
            HelperEzspStatus(HelperEzspState.UNSUPPORTED_NCP, ezspVersion = 14, joinState = HelperEzspJoinState.UNSUPPORTED_NCP, joinSeq = 1L),
            HelperEzspStatus(HelperEzspState.RADIO_UNRESPONSIVE, joinState = HelperEzspJoinState.FAILED, joinSeq = 1L),
        )) {
            val ctrl = controller(NativeEzspDaemon(pollStatus = { terminal }))
            assertTrue(ctrl.join())
            assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, ctrl.lastJoin?.outcome, "$terminal")
            assertNull(ctrl.lastJoin?.network)
        }
    }

    @Test fun anOffBeforeEzspJoinCancelsWithoutSending() {
        val daemon = NativeEzspDaemon()
        val ctrl = controller(daemon)
        assertTrue(ctrl.join { false })
        assertEquals(0, daemon.joinCalls)
        assertEquals(ZigbeeJoinOutcome.CANCELLED, ctrl.lastJoin?.outcome)
    }

    @Test fun aFailedStartOrRefusedEzspJoinReplacesPreviousAttemptWithSendFailed() {
        val daemon = NativeEzspDaemon(pollStatus = {
            HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joined = true, panId = "0x1234", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
        })
        val ctrl = controller(daemon)
        assertTrue(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.JOINED, ctrl.lastJoin?.outcome)

        daemon.joinStateReply = "stopped"
        assertFalse(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, ctrl.lastJoin?.outcome)

        daemon.joinStateReply = "searching"
        daemon.initiallyRunning = false
        daemon.startOk = false
        daemon.joinCalls = 0
        assertFalse(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, ctrl.lastJoin?.outcome)
    }

    @Test fun anOffOrDisableDuringStatusPollDropsLateJoinedResult() {
        var wanted = true
        val daemon = NativeEzspDaemon(pollStatus = { n ->
            if (n == 1) {
                wanted = false
                HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x573f", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
            } else {
                HelperEzspStatus(HelperEzspState.RUNNING, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 1L)
            }
        })
        val ctrl = controller(daemon)
        assertTrue(ctrl.join { wanted })
        // App stop / stillWanted() returning false ends the look without falsely asserting the radio stopped searching.
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, ctrl.lastJoin?.outcome)
        assertNull(ctrl.lastJoin?.network)
        assertEquals(2, daemon.statusPolls)

        lateinit var ctrl2: ZigbeeController
        val daemon2 = NativeEzspDaemon(pollStatus = { n ->
            if (n == 1) {
                ctrl2.disable()
                HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x573f", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
            } else {
                HelperEzspStatus(HelperEzspState.RUNNING, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 1L)
            }
        })
        ctrl2 = controller(daemon2)
        assertTrue(ctrl2.join())
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, ctrl2.lastJoin?.outcome)
        assertNull(ctrl2.lastJoin?.network)
    }

    @Test fun aHealthContainmentDuringPollEndsTheLook() {
        lateinit var ctrl: ZigbeeController
        val daemon = NativeEzspDaemon(pollStatus = { n ->
            if (n == 1) {
                AndroidZigbeeGatewayHealthSource(null, ctrl, daemon = FakeDaemon(), ezspMode = EzspSerialMode.MODE_115200_XON)
                    .contain(ZigbeeGatewayLayout.NATIVE_EZSP)
                HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x573f", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
            } else {
                HelperEzspStatus(HelperEzspState.RUNNING, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 1L)
            }
        })
        ctrl = controller(daemon)
        assertTrue(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, ctrl.lastJoin?.outcome)
        assertNull(ctrl.lastJoin?.network)
    }

    @Test fun anOlderLookNeverOverwritesANewerRequest() {
        val queued = mutableListOf<Runnable>()
        lateinit var ctrl: ZigbeeController
        var triggeredSecond = false
        val daemon = NativeEzspDaemon(pollStatus = { n ->
            if (!triggeredSecond) {
                triggeredSecond = true
                ctrl.join()
                HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x1111", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
            } else {
                HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x2222", channel = 20, joinState = HelperEzspJoinState.JOINED, joinSeq = 2L)
            }
        })
        ctrl = controller(daemon, observeLater = { queued += it })
        assertTrue(ctrl.join())
        queued.removeAt(0).run()
        assertEquals(2, daemon.joinCalls)
        assertEquals(ZigbeeJoinOutcome.SEARCHING, ctrl.lastJoin?.outcome)
        queued.single().run()
        assertEquals(ZigbeeJoinOutcome.JOINED, ctrl.lastJoin?.outcome)
        assertEquals("2222/20", ctrl.lastJoin?.network)
    }

    @Test fun joinObserverIgnoresStaleJoinSeqFromEarlierRequestAndClaimsOnlyOwnSeq() {
        val queued = mutableListOf<Runnable>()
        var observing = false
        var observerPolls = 0
        val daemon = NativeEzspDaemon(pollStatus = {
            if (!observing) {
                HelperEzspStatus(HelperEzspState.RUNNING, ezspVersion = 14, joinState = HelperEzspJoinState.IDLE, joinSeq = 1L)
            } else {
                when (observerPolls++) {
                    // Stale terminal result from superseded request #1 must NOT be claimed by request #2.
                    0 -> HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x1111", channel = 15, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
                    1 -> HelperEzspStatus(HelperEzspState.RUNNING, joined = false, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 2L)
                    else -> HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x2222", channel = 25, joinState = HelperEzspJoinState.JOINED, joinSeq = 2L)
                }
            }
        })
        val ctrl = controller(daemon, JoinTestClock(), observeLater = { queued += it })
        assertTrue(ctrl.join()) // seq=1
        assertTrue(ctrl.join()) // seq=2 supersedes seq=1
        observing = true
        queued.last().run()
        assertEquals(ZigbeeJoinOutcome.JOINED, ctrl.lastJoin?.outcome)
        assertEquals("2222/25", ctrl.lastJoin?.network)
        assertEquals(3, observerPolls)
    }

    @Test fun deadlineExpiryWhileHelperStillSearchingEndsUnobservedNotSearchEnded() {
        val clock = JoinTestClock()
        val ctrl = controller(
            NativeEzspDaemon(pollStatus = {
                HelperEzspStatus(HelperEzspState.RUNNING, joined = false, joinState = HelperEzspJoinState.SEARCHING, joinSeq = 1L)
            }),
            clock,
        )
        assertTrue(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, ctrl.lastJoin?.outcome)
        assertNull(ctrl.lastJoin?.network)
        assertTrue(clock.now >= ZigbeeController.NATIVE_JOIN_WAIT_MS)
    }

    @Test fun unreadableStatusThroughoutWaitEndsUnobserved() {
        val clock = JoinTestClock()
        val ctrl = controller(NativeEzspDaemon(pollStatus = { null }), clock)
        assertTrue(ctrl.join())
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, ctrl.lastJoin?.outcome)
        assertTrue(clock.now >= ZigbeeController.NATIVE_JOIN_WAIT_MS)
    }

    @Test fun diagnosticsLineAndLiveSnapshotCarryLastJoinWithoutLeakingIntoAttributes() {
        val before = ZigbeeHealthSnapshot(state = ZigbeeHealthState.STARTING, layout = "native-ezsp", joined = false, role = "Repeater")
        assertTrue(before.diagnosticLine().startsWith("[zigbee-health] state=starting layout=native-ezsp"))
        assertTrue(before.diagnosticLine().endsWith(" join=none"))
        val attempt = ZigbeeJoinAttempt(seq, ZigbeeJoinOutcome.JOINED, gatewayReady = true, received = true, network = "2345/20")
        assertTrue(
            before.copy(lastJoin = attempt).diagnosticLine().endsWith(
                " join=joined join_at=2026-12-13T15:16:56Z join_gateway_started=true " +
                    "join_received=true join_countdown=- join_network=2345/20 join_radio=-",
            ),
        )
        val cached = "[panel] model=x\n${before.diagnosticLine()}\n[voice] off\n"
        val live = before.copy(lastJoin = attempt).diagnosticLine()
        assertEquals("[panel] model=x\n$live\n[voice] off\n", withLiveZigbeeHealthLine(cached, live))
        assertEquals(cached, withLiveZigbeeHealthLine(cached, null))

        val ctrl = controller(NativeEzspDaemon(pollStatus = {
            HelperEzspStatus(HelperEzspState.RUNNING, joined = true, panId = "0x2345", channel = 20, joinState = HelperEzspJoinState.JOINED, joinSeq = 1L)
        }))
        val monitor = ZigbeeHealthMonitor(
            configuredOn = { true },
            source = AndroidZigbeeGatewayHealthSource(null, ctrl, daemon = FakeDaemon(), ezspMode = EzspSerialMode.MODE_115200_XON),
            onContain = {},
            onSnapshot = { _, _ -> },
        )
        assertNull(monitor.snapshot().lastJoin)
        ctrl.join()
        assertEquals(ZigbeeJoinOutcome.JOINED, monitor.snapshot().lastJoin?.outcome)
        assertTrue("requested_at_ms" !in monitor.snapshot().attributesJson())
    }
}
