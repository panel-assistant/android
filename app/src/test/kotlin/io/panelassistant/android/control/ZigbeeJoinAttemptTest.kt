package io.panelassistant.android.control

import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperZigbeeState
import io.panelassistant.android.platform.HelperZigbeeStateRead
import io.panelassistant.android.platform.RootShell
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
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
 * Request join on a stock 4.x gateway: one search in the vendor app's envelope, and what the gateway logs
 * about it becomes the last join attempt the diagnostics line and the Radio page show.
 */
class ZigbeeJoinAttemptTest {
    private val dir = "/vendor/bin/siliconlabs_host"
    private val seq = JoinTestClock.WALL

    // zgateway 2.9.0 lines captured from a stock 4.0.12 panel on 2026-12-13.
    private val ignoredPlain = """[INFO] [2026-12-13 15:39:52] mqtt_sub : topic: zigbee/system/pair, payload: {"pair":true}, property: :, :"""
    private val received = """[INFO] [2026-12-13 15:16:56] mqtt_sub : topic: zigbee/system/pair, payload: {"pair":true}, property: reqClientId:hapaneld_zp, reqSequence:$seq"""
    private val answered = """[INFO] [2026-12-13 15:39:44] mqtt_pub : topic: zigbee/system/pairing, payload: {"pairing":true,"countdown":180,"reason":"Pair request"}, property: reqClientId:hapaneld_zp, reqSequence:$seq"""
    private val answeredSomeoneElse = """[INFO] [2026-12-13 15:40:52] mqtt_pub : topic: zigbee/system/pairing, payload: {"pairing":true,"countdown":180,"reason":"Pair request"}, property: reqClientId:hapaneld_zp, reqSequence:1797176452000"""
    // No `paired` has been seen yet; a joined 2.8.0 gateway names its network in this form.
    private val network = """[INFO] [2026-12-09 19:51:54] mqtt_pub : topic: zigbee/system/pair-information, payload: {"panID":"573f","channel":15}, property: reqClientId:zigbee, reqSequence:1796845914764"""
    private val online = """{"online":true,"reason":"zigbee app start","firmware":"FWGW-AIB01-EFR32MG21-1.0.0-20220831.180000.000-FACTORY","software":""}"""

    private class Gateway(var role: String = "Repeater") : Daemon by FakeDaemon() {
        var running = true
        var readable = true
        override fun zigbeeStateRead() =
            if (readable) HelperZigbeeStateRead.Read(HelperZigbeeState(setOf("run.sh", "zgateway", "mosquitto"), running, false, null))
            else HelperZigbeeStateRead.Unavailable()
        override fun zigbeeRole() = role
    }

    /** Answers the availability read and the log reads by turn; records the commands in order. */
    private class ScriptedRoot(
        private val availability: String? = "",
        private val log: (Int) -> String? = { "" },
        private val logSize: String? = "52473",
        var publishes: Boolean = true,
        private val onAvailability: () -> Unit = {},
        private val output: String? = null,
    ) : RootShell {
        val commands = mutableListOf<String>()
        var logReads = 0
        override fun available() = true
        override fun run(cmd: String): Boolean { commands += cmd; return publishes }
        override fun runSingleAttempt(cmd: String, timeoutMs: Long) = run(cmd)
        override fun runOutput(cmd: String): String? = null
        override fun runBytes(cmd: String): ByteArray? = null
        override fun runOutputIsolatedBounded(cmd: String, maxBytes: Long, timeoutMs: Long): String? {
            commands += cmd
            return when {
                "zigbee/system/availability" in cmd -> availability.also { onAvailability() }
                cmd.startsWith("{ wc -c") -> logSize
                readsOutput(cmd) -> output
                "tail -c" in cmd -> log(logReads++)
                else -> null
            }
        }
        /** The one command that reads the gateway's output from a byte on; the log's read starts with `f=<log>`. */
        fun readsOutput(cmd: String) = ZigbeeController.GATEWAY_OUTPUT in cmd && "tail -c" in cmd
        fun searches() = commands.filter { "-t zigbee/system/pair -m" in it }
    }

    private fun controller(root: RootShell, clock: JoinTestClock = JoinTestClock()) =
        ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, Gateway(), clock, { it.run() })

    private fun ZigbeeController.join(stillWanted: () -> Boolean = { true }) =
        reconcile(true, requestJoin = true, joinStillWanted = stillWanted)

    @Test fun theSearchCarriesTheVendorAppsRequestPropertiesAndIsSentOnce() {
        val root = ScriptedRoot(log = { "$received\n$answered" })
        assertTrue(controller(root).join())
        val search = root.searches().single()
        assertTrue(
            search.endsWith(
                "-i hapaneld_zp -V 5 -D publish user-property reqClientId hapaneld_zp " +
                    "-D publish user-property reqSequence $seq -t zigbee/system/pair -m '{\"pair\":true}'",
            ),
            search,
        )
    }

    @Test fun aSearchIsSentWithoutWaitingForAStartingGatewayAndSaysItHadNotStarted() {
        val clock = JoinTestClock()
        val root = ScriptedRoot(availability = "", log = { "$received\n$answered" })
        val controller = controller(root, clock)
        assertTrue(controller.join())
        // A starting gateway queues the request and answers it when it starts: nothing to wait for.
        val availabilityRead = root.commands.indexOfFirst { "zigbee/system/availability" in it }
        assertTrue(availabilityRead < root.commands.indexOf(root.searches().single()))
        assertEquals(false, controller.lastJoin!!.gatewayReady)
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
    }

    @Test fun aStartedGatewayIsRecordedAsStarted() {
        val controller = controller(ScriptedRoot(availability = online, log = { "$received\n$answered" }))
        assertTrue(controller.join())
        assertEquals(true, controller.lastJoin!!.gatewayReady)
    }

    @Test fun anOffBeforeTheSearchCancelsIt() {
        val root = ScriptedRoot()
        val controller = controller(root)
        assertTrue(controller.join { false })
        assertTrue(root.searches().isEmpty())
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
    }

    @Test fun theAnswerIsFollowedFromTheLogOffsetTakenBeforeTheSearch() {
        val root = ScriptedRoot(log = { "$received\n$answered" })
        assertTrue(controller(root).join())
        val sizeRead = root.commands.indexOfFirst { it.startsWith("{ wc -c") }
        assertTrue(sizeRead < root.commands.indexOf(root.searches().single()))
        assertTrue(root.commands.any { "tail -c +52474" in it })
    }

    @Test fun aSearchingGatewayIsRecordedWithItsCountdownWhileItSearches() {
        val clock = JoinTestClock()
        var seen: ZigbeeJoinAttempt? = null
        lateinit var controller: ZigbeeController
        val root = ScriptedRoot(log = { if (it > 0) seen = seen ?: controller.lastJoin; "$received\n$answered" })
        controller = controller(root, clock)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.SEARCHING, seen?.outcome)
        assertEquals(180, seen?.countdown)
    }

    @Test fun aCountdownThatRunsOutWithoutANetworkIsTheSearchEnding() {
        val clock = JoinTestClock()
        val controller = controller(ScriptedRoot(log = { "$received\n$answered" }), clock)
        assertTrue(controller.join())
        val attempt = controller.lastJoin!!
        // The gateway announces no end: its own countdown bounds the look.
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, attempt.outcome)
        assertEquals(180, attempt.countdown)
        assertTrue(clock.now in 180_000L..(180_000L + ZigbeeController.SEARCH_POLL_MS + ZigbeeController.REPLY_POLL_MS))
    }

    @Test fun aNetworkAfterTheSearchIsAJoin() {
        val controller = controller(ScriptedRoot(log = { if (it < 2) "$received\n$answered" else "$received\n$answered\n$network" }))
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.JOINED, controller.lastJoin!!.outcome)
        assertEquals("573f/15", controller.lastJoin!!.network)
    }

    @Test fun aNetworkReportWithoutThisRequestIsNotAJoin() {
        val controller = controller(ScriptedRoot(log = { network }))
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.NOT_RECEIVED, controller.lastJoin!!.outcome)
        assertNull(controller.lastJoin!!.network)
    }

    @Test fun aMissingGatewayLogFailsTheReadInsteadOfReadingEmpty() {
        val controller = controller(ScriptedRoot())
        fun sh(cmd: String): Pair<Int, String> {
            val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
            val out = process.inputStream.bufferedReader().readText()
            return process.waitFor() to out
        }
        val missing = sh(controller.logSince(0, "/nonexistent/zgateway.log"))
        assertTrue(missing.first != 0, "a missing log must fail the read: ${missing.second}")
        val log = kotlin.io.path.createTempFile("zgateway", ".log").toFile()
        try {
            log.writeText("[INFO] boot\n$received\n")
            val read = sh(controller.logSince(0, log.path))
            assertEquals(0, read.first)
            assertEquals("$received\n", read.second)
        } finally {
            log.delete()
        }
    }

    @Test fun aJoinThatFailsBeforeItsSearchReplacesThePreviousRecord() {
        val root = ScriptedRoot(log = { "$received\n$answered" })
        val gateway = Gateway()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, gateway, JoinTestClock(), { it.run() })
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
        // The gateway is stopped and run.sh fails: this join was accepted but never sent.
        gateway.running = false
        root.publishes = false
        assertFalse(controller.join())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, controller.lastJoin!!.outcome)
        assertEquals(1, root.searches().size)
        // The gateway's state cannot be read at all.
        root.publishes = true
        gateway.running = true
        assertTrue(controller.join())
        gateway.readable = false
        assertFalse(controller.join())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, controller.lastJoin!!.outcome)
    }

    @Test fun aReceivedSearchTheGatewayNeverAnswersIsNoReply() {
        val clock = JoinTestClock()
        val controller = controller(ScriptedRoot(log = { received }), clock)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.NO_REPLY, controller.lastJoin!!.outcome)
        assertEquals(true, controller.lastJoin!!.received)
        assertTrue(clock.now in ZigbeeController.REPLY_WAIT_MS..(ZigbeeController.REPLY_WAIT_MS + ZigbeeController.REPLY_POLL_MS))
    }

    @Test fun anAnswerToAnotherRequestAndAPropertyLessSearchAreNotOurs() {
        val controller = controller(ScriptedRoot(log = { "$ignoredPlain\n$answeredSomeoneElse" }))
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.NOT_RECEIVED, controller.lastJoin!!.outcome)
        assertEquals(false, controller.lastJoin!!.received)
    }

    @Test fun anotherClientsRequestWithTheSameNumberIsNotOurs() {
        val theirs = "$received\n$answered".replace("reqClientId:hapaneld_zp", "reqClientId:zigbee")
        val controller = controller(ScriptedRoot(log = { theirs }))
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.NOT_RECEIVED, controller.lastJoin!!.outcome)
        assertEquals(false, controller.lastJoin!!.received)
    }

    @Test fun anOffWhileTheGatewaySearchesEndsTheLook() {
        val clock = JoinTestClock()
        var wanted = true
        val root = ScriptedRoot(log = { if (it == 1) wanted = false; "$received\n$answered" })
        val controller = controller(root, clock)
        assertTrue(controller.join { wanted })
        assertEquals(2, root.logReads, "no log read after the router was turned off")
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
    }

    @Test fun anOffDuringALogReadDropsWhatThatReadSaw() {
        var wanted = true
        val root = ScriptedRoot(log = { if (it == 1) { wanted = false; "$received\n$answered\n$network" } else "$received\n$answered" })
        val controller = controller(root)
        assertTrue(controller.join { wanted })
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
        assertNull(controller.lastJoin!!.network)
    }

    @Test fun anOffAndOnDuringALogReadStillEndTheLook() {
        lateinit var controller: ZigbeeController
        val root = ScriptedRoot(log = {
            if (it == 1) { controller.disable(); "$received\n$answered\n$network" } else "$received\n$answered"
        })
        controller = controller(root)
        assertTrue(controller.join()) // the setting reads ON again by the time the read returns
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
        assertNull(controller.lastJoin!!.network)
        assertEquals(2, root.logReads, "no log read after the gateway was stopped")
    }

    @Test fun aHealthContainmentDuringALogReadEndsTheLook() {
        lateinit var controller: ZigbeeController
        val root = ScriptedRoot(log = {
            if (it == 1) {
                AndroidZigbeeGatewayHealthSource(dir, controller, daemon = Gateway(), productVersion = { null })
                    .contain(ZigbeeGatewayLayout.VENDOR_4X)
                "$received\n$answered\n$network"
            } else "$received\n$answered"
        })
        controller = controller(root)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
        assertNull(controller.lastJoin!!.network)
    }

    @Test fun aPublishThatFailsIsRecorded() {
        val controller = controller(ScriptedRoot(publishes = false))
        assertFalse(controller.join())
        assertEquals(ZigbeeJoinOutcome.SEND_FAILED, controller.lastJoin!!.outcome)
    }

    @Test fun anUnreadableLogLeavesTheAnswerUnobserved() {
        val root = ScriptedRoot(logSize = null)
        val controller = controller(root)
        assertTrue(controller.join())
        assertEquals(1, root.searches().size)
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, controller.lastJoin!!.outcome)
        assertEquals(0, root.logReads)
    }

    @Test fun theDiagnosticsLineNamesTheLastJoinAndItsOutcome() {
        val none = ZigbeeHealthSnapshot(state = ZigbeeHealthState.STARTING, layout = "vendor-native-4.x", joined = false, role = "Repeater")
        assertTrue(none.diagnosticLine().startsWith("[zigbee-health] state=starting layout=vendor-native-4.x"))
        assertTrue(none.diagnosticLine().endsWith(" join=none"))
        val attempt = ZigbeeJoinAttempt(seq, ZigbeeJoinOutcome.SEARCH_ENDED, gatewayReady = false, received = true, countdown = 180)
        assertTrue(
            none.copy(lastJoin = attempt).diagnosticLine().endsWith(
                " join=search_ended join_at=2026-12-13T15:16:56Z join_gateway_started=false " +
                    "join_received=true join_countdown=180 join_network=- join_radio=-",
            ),
        )
    }

    @Test fun anOffWhileTheGatewayIsReadCancelsTheSearch() {
        var wanted = true
        val root = ScriptedRoot(onAvailability = { wanted = false })
        val controller = controller(root)
        assertTrue(controller.join { wanted })
        assertTrue(root.searches().isEmpty())
        assertEquals(ZigbeeJoinOutcome.CANCELLED, controller.lastJoin!!.outcome)
    }

    @Test fun anOlderLookNeverOverwritesANewerRequest() {
        val queued = mutableListOf<Runnable>()
        lateinit var controller: ZigbeeController
        var newer = false
        // A second Request join begins while the first look's log read is blocked.
        val root = ScriptedRoot(log = { if (!newer) { newer = true; controller.join() }; "$received\n$answered" })
        controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, Gateway(), JoinTestClock(), { queued += it })
        assertTrue(controller.join())
        queued.removeAt(0).run()
        assertEquals(2, root.searches().size)
        assertEquals(ZigbeeJoinOutcome.WAITING, controller.lastJoin!!.outcome)
        queued.single().run()
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
    }

    @Test fun failedLogReadsLeaveTheAnswerUnknown() {
        val unread = controller(ScriptedRoot(log = { null }))
        assertTrue(unread.join())
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, unread.lastJoin!!.outcome)
        assertNull(unread.lastJoin!!.received)
        // The request was seen, then every read failed until the wait ended: unknown, never no_reply.
        val partly = controller(ScriptedRoot(log = { if (it == 0) received else null }))
        assertTrue(partly.join())
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, partly.lastJoin!!.outcome)
        assertEquals(true, partly.lastJoin!!.received)
    }

    @Test fun aDiagnosticsDumpBuiltBeforeTheJoinCarriesTheCurrentZigbeeLine() {
        val before = ZigbeeHealthSnapshot(state = ZigbeeHealthState.STARTING, layout = "vendor-native-4.x", joined = false, role = "Repeater")
        val cached = "[panel] model=x\n${before.diagnosticLine()}\n[voice] off\n"
        val live = before.copy(lastJoin = ZigbeeJoinAttempt(seq, ZigbeeJoinOutcome.SEARCHING, gatewayReady = true, received = true, countdown = 180))
            .diagnosticLine()
        val served = withLiveZigbeeHealthLine(cached, live)
        assertEquals("[panel] model=x\n$live\n[voice] off\n", served)
        assertTrue(served.contains(" join=searching "))
        assertEquals(cached, withLiveZigbeeHealthLine(cached, null))
        assertEquals("[panel] model=x\n", withLiveZigbeeHealthLine("[panel] model=x\n", live))
    }

    @Test fun theSnapshotCarriesTheControllersLastJoinAsSoonAsItChanges() {
        val controller = controller(ScriptedRoot(log = { received }))
        val monitor = ZigbeeHealthMonitor(
            configuredOn = { true },
            source = AndroidZigbeeGatewayHealthSource(dir, controller, root = FakeRootShell(), daemon = Gateway()),
            onContain = {},
            onSnapshot = { _, _ -> },
        )
        assertNull(monitor.snapshot().lastJoin)
        controller.join()
        assertEquals(ZigbeeJoinOutcome.NO_REPLY, monitor.snapshot().lastJoin?.outcome)
        // Entity attributes never carry it.
        assertTrue("requested_at_ms" !in monitor.snapshot().attributesJson())
    }

    // zgateway 2.9.0 console output captured from a stock 4.0.12 panel whose radio is silent, 2026-12-15.
    private val deadStart = "ERROR: NCP EZSP protocol version of 0xFF does not match Host version 0x08"
    private val deadSteering = "pJoin for 180 sec: 0x28\nNWK Steering: Start: 0x28"

    @Test fun theGatewayOutputSaysWhatTheRadioDid() {
        fun radio(window: String, silentAtStart: Boolean = false) = ZigbeeGatewayOutput.read(window, silentAtStart).radio
        assertEquals(ZigbeeJoinRadio.NOT_ANSWERING, radio(deadSteering, silentAtStart = true))
        // A failed steering start without the no-answer line says the search did not start, not why.
        assertEquals(ZigbeeJoinRadio.REFUSED, radio(deadSteering))
        // A radio that answers with another EZSP version is not a silent one.
        assertEquals(ZigbeeJoinRadio.QUIET, radio("ERROR: NCP EZSP protocol version of 0x0D does not match Host version 0x08"))
        // A start-up that failed once proves nothing against a radio that scanned in this search.
        assertEquals(
            ZigbeeJoinRadio.SCANNED,
            radio("NWK Steering: Start: 0x0\nExamining beacon on channel 15 with panId 0x573F", silentAtStart = true),
        )
        // The network-steering plugin on a node that already has a network only opens permit join.
        assertEquals(ZigbeeJoinRadio.ON_A_NETWORK, radio("pJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0"))
        assertEquals(ZigbeeJoinRadio.QUIET, radio(""))
        // The verdict is taken over every line, however many follow the scan; only the kept lines are capped.
        val long = ZigbeeGatewayOutput.read("Examining beacon on channel 15 with panId 0x573F\n" + "$deadStart\n".repeat(40), false)
        assertEquals(ZigbeeJoinRadio.SCANNED, long.radio)
        assertEquals(30, long.lines.size)
        // Only radio lines are kept: no payloads.
        val kept = ZigbeeGatewayOutput.read("{\"topic\":\"zigbee/system/pair\",\"payload\":\"{}\"}\n$deadSteering", true).lines
        assertEquals(listOf("start-up: ${ZigbeeGatewayOutput.DEAD}") + deadSteering.lines(), kept)
    }

    @Test fun theLastJoinCarriesWhatTheRadioDidDuringTheSearch() {
        val root = ScriptedRoot(
            log = { "$received\n$answered" },
            logSize = "52473\n1000 4242, 0",
            output = "pJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0",
        )
        val controller = controller(root)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinRadio.ON_A_NETWORK, controller.lastJoin!!.radio)
        assertTrue(controller.lastJoin!!.diagnosticFields().endsWith(" join_radio=on_a_network"))
        assertEquals("on_a_network", controller.lastJoin!!.json().getString("radio"))
        // The output is read from where it stood when the search was sent, while the same gateway writes it.
        val outputRead = root.commands.single(root::readsOutput)
        assertTrue("tail -c +1001" in outputRead, outputRead)
        assertTrue("[ \"\$ids\" = '4242,' ]" in outputRead, outputRead)
    }

    @Test fun anOutputThatCannotBeReadIsNotCaptured() {
        // A read that fails, times out or passes its byte cap comes back as nothing: never part of a window.
        val root = ScriptedRoot(log = { "$received\n$answered" }, logSize = "52473\n1000 4242, 1", output = null)
        val controller = controller(root)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, controller.lastJoin!!.radio)
        assertTrue(controller.lastJoin!!.diagnosticFields().endsWith(" join_radio=not_captured"))
    }

    @Test fun aGatewayStartedWithoutItsOutputKeptIsNotCaptured() {
        val root = ScriptedRoot(log = { "$received\n$answered" }, logSize = "52473\n-")
        val controller = controller(root)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, controller.lastJoin!!.radio)
        assertTrue(root.commands.none(root::readsOutput))
    }

    /** Runs [cmd] in sh: its exit status and its output. */
    private fun sh(cmd: String, path: java.io.File? = null): Pair<Int, String> {
        val builder = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true)
        path?.let { builder.environment()["PATH"] = "${it.path}:${System.getenv("PATH")}" }
        val process = builder.start()
        val out = process.inputStream.bufferedReader().readText()
        return process.waitFor() to out
    }

    private fun capture(out: java.io.File, gateway: String, maxBytes: Long = 1_048_576L, path: java.io.File? = null) =
        ZigbeeController.Capture.parse(sh(ZigbeeController.offsetsCommand(out.path, gateway, maxBytes), path).second.lines()[1])

    /** A stand-in gateway: a copy of `sleep` under a name of its own, its stdout appended to [out]. */
    private fun <T> withGateway(out: java.io.File, block: (String) -> T): T {
        val dir = kotlin.io.path.createTempDirectory("zgw").toFile()
        val name = "zgw${System.nanoTime() % 100_000_000}"
        val bin = java.io.File(dir, name)
        java.io.File(sh("command -v sleep").second.trim()).copyTo(bin)
        bin.setExecutable(true)
        val process = ProcessBuilder(bin.path, "30").redirectOutput(ProcessBuilder.Redirect.appendTo(out)).start()
        try {
            return block(name)
        } finally {
            process.destroy()
            process.waitFor()
            dir.deleteRecursively()
        }
    }

    @Test fun theOutputReadIsTheWholeWindowSinceTheSend() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        try {
            val before = "Reset info: 11 (SOFTWARE)\n$deadStart\nNWK Steering: Start: 0x0\n"
            val window = "{\"topic\":\"zigbee/system/pair\",\"payload\":\"{}\"}\n$deadSteering\n"
            out.writeText(before + window)
            withGateway(out) { gateway ->
                val now = capture(out, gateway)!!
                assertTrue(now.silentAtStart)
                val (status, read) = sh(controller.outputSince(now.copy(offset = before.length.toLong()), out.path, gateway))
                assertEquals(0 to window, status to read)
                assertEquals(ZigbeeJoinRadio.NOT_ANSWERING, ZigbeeGatewayOutput.read(read, now.silentAtStart).radio)
            }
        } finally {
            out.delete()
        }
    }

    @Test fun aReadThatFailsIsNotAWindow() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        val shim = kotlin.io.path.createTempDirectory("shim").toFile()
        try {
            out.writeText("Reset info: 11\nNWK Steering: Start: 0x0\nExamining beacon on channel 15 with panId 0x573F\n")
            withGateway(out) { gateway ->
                val now = capture(out, gateway)!!.copy(offset = 15)
                assertEquals(0, sh(controller.outputSince(now, out.path, gateway)).first)
                // A `tail` that prints part of the window and fails: the exit status says so.
                java.io.File(shim, "tail").apply {
                    writeText("#!/bin/sh\necho 'Examining beacon on channel 11 with panId 0x1234'; exit 1\n")
                    setExecutable(true)
                }
                assertNotEquals(0, sh(controller.outputSince(now, out.path, gateway), shim).first)
                // An output cut below the offset since the send is not the window either.
                assertNotEquals(0, sh(controller.outputSince(now.copy(offset = out.length() + 1), out.path, gateway)).first)
                // A start-up search that fails (grep's status 2) gives no capture at all.
                java.io.File(shim, "tail").delete()
                java.io.File(shim, "grep").apply { writeText("#!/bin/sh\nexit 2\n"); setExecutable(true) }
                assertNull(capture(out, gateway, path = shim))
            }
        } finally {
            out.delete()
            shim.deleteRecursively()
        }
    }

    @Test fun anOutputTheRunningGatewayDoesNotWriteIsNotItsOutput() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        val elsewhere = kotlin.io.path.createTempFile("zgateway", ".other").toFile().canonicalFile
        try {
            out.writeText("$deadStart\n")
            // No gateway runs: a file left from an earlier one is not this gateway's output.
            assertNotEquals(0, sh(controller.outputSince(ZigbeeController.Capture(0, "1,", false), out.path, "zgwnotrunning")).first)
            assertNull(capture(out, "zgwnotrunning"))
            // A gateway that writes its output somewhere else.
            withGateway(elsewhere) { gateway ->
                assertNotEquals(0, sh(controller.outputSince(ZigbeeController.Capture(0, "1,", false), out.path, gateway)).first)
                assertNull(capture(out, gateway))
            }
            // The gateway that writes to it: its size is the offset, with that gateway's pid.
            val first = withGateway(out) { gateway -> capture(out, gateway)!!.also { assertEquals(out.length(), it.offset) } }
            // A gateway started since at the same path is not the one the search was sent to.
            withGateway(out) { gateway ->
                assertNotEquals(first.gateways, capture(out, gateway)!!.gateways)
                assertNotEquals(0, sh(controller.outputSince(first, out.path, gateway)).first)
            }
        } finally {
            out.delete()
            elsewhere.delete()
        }
    }

    @Test fun aSilentRadioLinePrintedDuringTheSendIsNotLost() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        val shim = kotlin.io.path.createTempDirectory("shim").toFile()
        try {
            out.writeText("Reset info: 11\n")
            // The gateway prints its start-up failure just after the search for it ran.
            val grep = sh("command -v grep").second.trim()
            java.io.File(shim, "grep").apply {
                writeText("#!/bin/sh\n$grep \"\$@\"; s=\$?; for a; do f=\$a; done; echo '$deadStart' >> \"\$f\"; exit \$s\n")
                setExecutable(true)
            }
            withGateway(out) { gateway ->
                val now = capture(out, gateway, path = shim)!!
                val (status, window) = sh(controller.outputSince(now, out.path, gateway))
                assertEquals(0, status)
                assertEquals(ZigbeeJoinRadio.NOT_ANSWERING, ZigbeeGatewayOutput.read(window, now.silentAtStart).radio)
            }
        } finally {
            out.delete()
            shim.deleteRecursively()
        }
    }

    @Test fun cuttingALongOutputKeepsWhatItsStartUpShowed() {
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        try {
            out.writeText("Reset info: 11\n$deadStart\n" + "{\"topic\":\"zigbee/system/heartbeat\"}\n".repeat(20))
            withGateway(out) { gateway ->
                val cut = capture(out, gateway, maxBytes = 100)!!
                assertTrue(cut.silentAtStart)
                assertEquals("${ZigbeeGatewayOutput.DEAD}\n", out.readText())
                assertEquals(out.length(), cut.offset)
                // The gateway does not print it again: the next search still knows the radio never answered.
                assertTrue(capture(out, gateway)!!.silentAtStart)
            }
        } finally {
            out.delete()
        }
    }

    @Test fun aGatewayAnEarlierBuildStartedIsStillReadAndCut() {
        val controller = controller(ScriptedRoot())
        val old = kotlin.io.path.createTempFile("old", ".out").toFile().canonicalFile
        val other = kotlin.io.path.createTempFile("other", ".out").toFile().canonicalFile
        try {
            old.writeText("Reset info: 11\n$deadStart\n")
            withGateway(old) { gateway ->
                fun offsets(maxBytes: Long) = ZigbeeController.Capture.parse(
                    sh(ZigbeeController.offsetsCommand(process = gateway, maxBytes = maxBytes, oldOutput = old.path)).second.lines()[1],
                )!!
                val now = offsets(1_000L)
                old.appendText("$deadSteering\n")
                assertEquals(0 to "$deadSteering\n", sh(controller.outputSince(now, process = gateway, oldOutput = old.path)))
                assertTrue(offsets(10L).silentAtStart)
                assertEquals("${ZigbeeGatewayOutput.DEAD}\n", old.readText())
            }
            // Gateways that write to different files share no window, even when each file is one of ours.
            withGateway(old) { gateway ->
                val second = ProcessBuilder(sh("readlink /proc/\$(pidof $gateway)/exe").second.trim(), "30")
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(other)).start()
                try {
                    val read = sh(ZigbeeController.offsetsCommand(other.path, gateway, oldOutput = old.path)).second
                    assertEquals("-", read.lines()[1])
                } finally {
                    second.destroy()
                    second.waitFor()
                }
            }
        } finally {
            old.delete()
            other.delete()
        }
    }

    @Test fun theOldOutputGoesOnceNothingWritesThere() {
        val controller = controller(ScriptedRoot())
        val old = kotlin.io.path.createTempDirectory("old").toFile().canonicalFile
        try {
            val out = java.io.File(old, "output.txt").apply { writeText("Reset info: 11\n") }
            // The gateway may be gone while the broker started with it still writes there, so any writer counts.
            withGateway(out) {
                sh(controller.removeOldOutputCommand(old.path))
                assertEquals("Reset info: 11\n", out.readText())
            }
            assertEquals(0 to "", sh(controller.removeOldOutputCommand(old.path)))
            assertFalse(old.exists())
            assertEquals(0 to "", sh(controller.removeOldOutputCommand(old.path)))
        } finally {
            old.deleteRecursively()
        }
    }

    @Test fun onlyAPanelWithAGatewayIsAskedToRemoveTheOldOutput() {
        val root = ScriptedRoot()
        ZigbeeController(fakeProfile(zigbeeGatewayDir = null), root, Gateway()).removeOldOutput()
        assertTrue(root.commands.isEmpty())
        controller(root).removeOldOutput()
        assertEquals(1, root.commands.size)
    }

    /**
     * Runs the start command for a stand-in run.sh. Only root can mount, so `mount` and `umount` are stand-ins:
     * mounting records its arguments and the directory's mode and ends with [mountStatus], and an unmount after
     * it is recorded too.
     */
    private fun start(dir: java.io.File, mountStatus: Int): String {
        val shim = java.io.File(dir, "shim").apply { mkdirs() }
        fun script(name: String, text: String) =
            java.io.File(shim, name).apply { writeText("#!/bin/sh\n$text\n"); setExecutable(true) }
        script("mount", "for d; do :; done; { echo \"\$*\"; stat -c %a \"\$d\"; } > ${dir.path}/mounted; exit $mountStatus")
        script("umount", "[ ! -e ${dir.path}/mounted ] || echo \"\$*\" >> ${dir.path}/unmounted")
        java.io.File(dir, "run.sh").writeText(
            "exec 3< /proc/\$\$/fd/1; echo started > ${dir.path}/ran; echo 'Reset info: 11'; cat <&3 > ${dir.path}/kept\n",
        )
        sh(controller(ScriptedRoot()).startCommand(dir.path, "${dir.path}/out", "${dir.path}/old"), shim)
        return java.io.File(dir, "mounted").readText()
    }

    @Test fun theGatewayWritesToABoundedMemoryFileAndLeavesNothingBehind() {
        val dir = kotlin.io.path.createTempDirectory("gw").toFile().canonicalFile
        try {
            // An interrupted start's directory, and the one an earlier build kept on flash.
            for (left in listOf("out", "old")) java.io.File(dir, left).apply { mkdirs(); resolve("output.txt").writeText("earlier\n") }
            val mounted = start(dir, mountStatus = 0)
            // The memory file system's own size limit is what bounds the output, whatever the gateway prints.
            assertEquals(
                "-t tmpfs -o size=${ZigbeeController.OUTPUT_LIMIT_BYTES},mode=700 tmpfs ${dir.path}/out\n700\n", mounted,
            )
            assertEquals("Reset info: 11\n", java.io.File(dir, "kept").readText())
            // Detached before the gateway starts, so it ends with its last writer.
            assertEquals("-l ${dir.path}/out\n", java.io.File(dir, "unmounted").readText())
            assertFalse(java.io.File(dir, "out").exists())
            assertFalse(java.io.File(dir, "old").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun theGatewayStartsWithoutItsOutputWhenMemoryCannotBeMounted() {
        val dir = kotlin.io.path.createTempDirectory("gw").toFile().canonicalFile
        try {
            start(dir, mountStatus = 1)
            assertTrue(java.io.File(dir, "ran").exists(), "run.sh must run without its output file")
            // Never an unbounded file in the directory itself.
            assertEquals("", java.io.File(dir, "kept").readText())
            assertFalse(java.io.File(dir, "out").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun anUnreadableGatewayLogStillRecordsWhatTheRadioDid() {
        val root = ScriptedRoot(
            log = { "$received\n$answered" },
            logSize = "-\n1000 4242, 0",
            output = "pJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0",
        )
        val looks = mutableListOf<Runnable>()
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, Gateway(), JoinTestClock(), { looks += it })
        assertTrue(controller.join())
        // Until the radio's lines are read the join is still open, so the Install page keeps following it.
        assertEquals(ZigbeeJoinOutcome.WAITING, controller.lastJoin!!.outcome)
        assertEquals(null, controller.lastJoin!!.radio)
        looks.single().run()
        assertEquals(ZigbeeJoinOutcome.UNOBSERVED, controller.lastJoin!!.outcome)
        assertEquals(ZigbeeJoinRadio.ON_A_NETWORK, controller.lastJoin!!.radio)
        assertEquals(0, root.logReads)
    }

    @Test fun theStockGatewayIsStartedWithItsOutputKept() {
        val root = ScriptedRoot(log = { "$received\n$answered" })
        val gateway = Gateway().apply { running = false }
        val controller = ZigbeeController(fakeProfile(zigbeeGatewayDir = dir), root, gateway, JoinTestClock(), { it.run() })
        controller.enable()
        assertEquals(controller.startCommand(dir), root.commands.single { "run.sh" in it })
    }
}
