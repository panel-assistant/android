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
                cmd.startsWith("f=${ZigbeeController.GATEWAY_OUTPUT}") -> output
                "tail -c" in cmd -> log(logReads++)
                else -> null
            }
        }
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
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
    }

    @Test fun anOffDuringALogReadDropsWhatThatReadSaw() {
        var wanted = true
        val root = ScriptedRoot(log = { if (it == 1) { wanted = false; "$received\n$answered\n$network" } else "$received\n$answered" })
        val controller = controller(root)
        assertTrue(controller.join { wanted })
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
        assertNull(controller.lastJoin!!.network)
    }

    @Test fun anOffAndOnDuringALogReadStillEndTheLook() {
        lateinit var controller: ZigbeeController
        val root = ScriptedRoot(log = {
            if (it == 1) { controller.disable(); "$received\n$answered\n$network" } else "$received\n$answered"
        })
        controller = controller(root)
        assertTrue(controller.join()) // the setting reads ON again by the time the read returns
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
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
        assertEquals(ZigbeeJoinOutcome.SEARCH_ENDED, controller.lastJoin!!.outcome)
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
        fun radio(text: String) = ZigbeeGatewayOutput.read(text).radio
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, radio("#none"))
        assertEquals(ZigbeeJoinRadio.NOT_ANSWERING, radio("#start\n$deadStart\n#window\n$deadSteering\n#end"))
        // A failed steering start without the no-answer line says the search did not start, not why.
        assertEquals(ZigbeeJoinRadio.REFUSED, radio("#start\n#window\n$deadSteering\n#end"))
        // A radio that answers with another EZSP version is not a silent one.
        assertEquals(ZigbeeJoinRadio.QUIET, radio("#start\n#window\nERROR: NCP EZSP protocol version of 0x0D does not match Host version 0x08\n#end"))
        // A start-up that failed once proves nothing against a radio that scanned in this search.
        assertEquals(
            ZigbeeJoinRadio.SCANNED,
            radio("#start\n$deadStart\n#window\nNWK Steering: Start: 0x0\nExamining beacon on channel 15 with panId 0x573F\n#end"),
        )
        // The network-steering plugin on a node that already has a network only opens permit join.
        assertEquals(ZigbeeJoinRadio.ON_A_NETWORK, radio("#start\n#window\npJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0\n#end"))
        assertEquals(
            ZigbeeJoinRadio.SCANNED,
            radio("#start\n#window\nNWK Steering: Start: 0x0\nExamining beacon on channel 15 with panId 0x573F\n#end"),
        )
        assertEquals(ZigbeeJoinRadio.QUIET, radio("#start\n#window\n#end"))
        // A read cut short before its markers is no answer at all, not a quiet radio.
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, radio("pJoin for 180 sec: 0x0"))
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, radio("#start\n$deadStart"))
        // A window read that failed after its marker: neither quiet nor what its partial lines say.
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, radio("#start\n#window\n"))
        assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, radio("#start\n#window\nExamining beacon on channel 15 with panId 0x573F"))
    }

    @Test fun theLastJoinCarriesWhatTheRadioDidDuringTheSearch() {
        val root = ScriptedRoot(
            log = { "$received\n$answered" },
            logSize = "52473\n1000 4242,",
            output = "#start\n#window\npJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0\n#end",
        )
        val controller = controller(root)
        assertTrue(controller.join())
        assertEquals(ZigbeeJoinRadio.ON_A_NETWORK, controller.lastJoin!!.radio)
        assertTrue(controller.lastJoin!!.diagnosticFields().endsWith(" join_radio=on_a_network"))
        assertEquals("on_a_network", controller.lastJoin!!.json().getString("radio"))
        // The output is read from where it stood when the search was sent.
        val outputRead = root.commands.single { it.startsWith("f=${ZigbeeController.GATEWAY_OUTPUT}") }
        assertTrue("tail -c +1001" in outputRead, outputRead)
        // Only while the gateway that was writing it at the send still is.
        assertTrue("[ \"\$ids\" = '4242,' ]" in outputRead, outputRead)
    }

    @Test fun anOutputThatCannotBeReadIsNotCaptured() {
        val root = ScriptedRoot(log = { "$received\n$answered" }, logSize = "52473\n1000 4242,", output = null)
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
        assertTrue(root.commands.none { it.startsWith("f=${ZigbeeController.GATEWAY_OUTPUT}") })
    }

    private fun sh(cmd: String): String {
        val process = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        return process.inputStream.bufferedReader().readText().also { process.waitFor() }
    }

    /** A stand-in gateway: a copy of `sleep` under a name of its own, its stdout appended to [out]. */
    private fun <T> withGateway(out: java.io.File, block: (String) -> T): T {
        val dir = kotlin.io.path.createTempDirectory("zgw").toFile()
        val name = "zgw${System.nanoTime() % 100_000_000}"
        val bin = java.io.File(dir, name)
        java.io.File(sh("command -v sleep").trim()).copyTo(bin)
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

    @Test fun theOutputReadKeepsOnlyRadioLinesFromTheSearchAndTheStartUpFailure() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        try {
            val before = "Reset info: 11 (SOFTWARE)\n$deadStart\nNWK Steering: Start: 0x0\n"
            out.writeText(before + "{\"topic\":\"zigbee/system/pair\",\"payload\":\"{}\"}\n$deadSteering\n")
            withGateway(out) { gateway ->
                val now = ZigbeeController.Capture.parse(sh(ZigbeeController.offsetsCommand(out.path, gateway)).lines()[1])!!
                val read = sh(controller.outputSince(now.copy(offset = before.length.toLong()), out.path, gateway))
                assertEquals("#start\n$deadStart\n#window\n$deadSteering\n#end\n", read)
                assertEquals(ZigbeeJoinRadio.NOT_ANSWERING, ZigbeeGatewayOutput.read(read).radio)
            }
        } finally {
            out.delete()
        }
    }

    @Test fun aWindowReadThatFailsIsNotCaptured() {
        val controller = controller(ScriptedRoot())
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        val shim = kotlin.io.path.createTempDirectory("shim").toFile()
        try {
            out.writeText("Reset info: 11\nNWK Steering: Start: 0x0\nExamining beacon on channel 15 with panId 0x573F\n")
            // A `tail -c` that prints part of the window and fails; `tail -n` stays the real one.
            val tail = sh("command -v tail").trim()
            java.io.File(shim, "tail").apply {
                writeText("#!/bin/sh\nif [ \"\$1\" = -c ]; then echo 'Examining beacon on channel 11 with panId 0x1234'; exit 1; fi\nexec $tail \"\$@\"\n")
                setExecutable(true)
            }
            withGateway(out) { gateway ->
                val now = ZigbeeController.Capture.parse(sh(ZigbeeController.offsetsCommand(out.path, gateway)).lines()[1])!!
                val read = sh("PATH=${shim.path}:\$PATH; " + controller.outputSince(now.copy(offset = 15), out.path, gateway))
                assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, ZigbeeGatewayOutput.read(read).radio, read)
                // A start-up read that fails (grep's status 2) is not whole either.
                java.io.File(shim, "tail").delete()
                val grep = sh("command -v grep").trim()
                java.io.File(shim, "grep").apply {
                    writeText("#!/bin/sh\nif [ \"\$1\" = -m ]; then exit 2; fi\nexec $grep \"\$@\"\n")
                    setExecutable(true)
                }
                val failedStart = sh("PATH=${shim.path}:\$PATH; " + controller.outputSince(now.copy(offset = 15), out.path, gateway))
                assertEquals(ZigbeeJoinRadio.NOT_CAPTURED, ZigbeeGatewayOutput.read(failedStart).radio, failedStart)
                // The same read with the real tools is whole.
                val whole = sh(controller.outputSince(now.copy(offset = 15), out.path, gateway))
                assertEquals(ZigbeeJoinRadio.SCANNED, ZigbeeGatewayOutput.read(whole).radio, whole)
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
            assertEquals("#none\n", sh(controller.outputSince(ZigbeeController.Capture(0, "1,"), out.path, "zgwnotrunning")))
            assertEquals("-", sh(ZigbeeController.offsetsCommand(out.path, "zgwnotrunning")).lines()[1])
            // A gateway that writes its output somewhere else.
            withGateway(elsewhere) { gateway ->
                assertEquals("#none\n", sh(controller.outputSince(ZigbeeController.Capture(0, "1,"), out.path, gateway)))
                assertEquals("-", sh(ZigbeeController.offsetsCommand(out.path, gateway)).lines()[1])
            }
            // The gateway that writes to it: its size is the offset, with that gateway's pid.
            val first = withGateway(out) { gateway ->
                ZigbeeController.Capture.parse(sh(ZigbeeController.offsetsCommand(out.path, gateway)).lines()[1])!!
                    .also { assertEquals(out.length(), it.offset) }
            }
            // A gateway started since at the same path is not the one the search was sent to.
            withGateway(out) { gateway ->
                val now = ZigbeeController.Capture.parse(sh(ZigbeeController.offsetsCommand(out.path, gateway)).lines()[1])!!
                assertNotEquals(first.gateways, now.gateways)
                assertEquals("#none\n", sh(controller.outputSince(first, out.path, gateway)))
            }
        } finally {
            out.delete()
            elsewhere.delete()
        }
    }

    @Test fun cuttingALongOutputKeepsTheStartUpFailure() {
        val out = kotlin.io.path.createTempFile("zgateway", ".out").toFile().canonicalFile
        try {
            out.writeText("Reset info: 11\n$deadStart\n" + "{\"topic\":\"zigbee/system/heartbeat\"}\n".repeat(20))
            withGateway(out) { gateway ->
                val capture = ZigbeeController.Capture.parse(
                    sh(ZigbeeController.offsetsCommand(out.path, gateway, maxBytes = 100)).lines()[1],
                )!!
                assertEquals("$deadStart\n", out.readText())
                assertEquals(out.length(), capture.offset)
            }
        } finally {
            out.delete()
        }
    }

    @Test fun theGatewayStartsWhenItsOutputFileCannotBeMade() {
        val controller = controller(ScriptedRoot())
        val dir = kotlin.io.path.createTempDirectory("gw").toFile()
        try {
            java.io.File(dir, "run.sh").writeText("echo started > ${dir.path}/ran; echo 'Reset info: 11'\n")
            sh(controller.startCommand(dir.path, "${dir.path}/missing/out"))
            assertTrue(java.io.File(dir, "ran").exists(), "run.sh must run without its output file")
            java.io.File(dir, "ran").delete()
            // The directory is made fresh, closed to everyone but its owner, and keeps only this start's output.
            val outDir = java.io.File(dir, "out").apply { mkdirs(); java.io.File(this, "output.txt").writeText("an earlier gateway's lines\n") }
            sh(controller.startCommand(dir.path, outDir.path))
            assertTrue(java.io.File(dir, "ran").exists())
            assertEquals("Reset info: 11\n", java.io.File(outDir, "output.txt").readText())
            assertEquals("rwx------", java.nio.file.attribute.PosixFilePermissions.toString(
                java.nio.file.Files.getPosixFilePermissions(outDir.toPath())))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun anUnreadableGatewayLogStillRecordsWhatTheRadioDid() {
        val root = ScriptedRoot(
            log = { "$received\n$answered" },
            logSize = "-\n1000 4242,",
            output = "#start\n#window\npJoin for 180 sec: 0x0\nNWK Steering: Start: 0x0\n#end",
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
