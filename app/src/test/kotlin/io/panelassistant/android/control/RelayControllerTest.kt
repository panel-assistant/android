package io.panelassistant.android.control

import io.panelassistant.android.device.profile.BundledProfileFixtures
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperGpioState
import io.panelassistant.android.platform.HelperRelayClass
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.ZigbeeReadFixture
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Helper observations and real root-actuator effects through the controller's production seams. */
class RelayControllerTest {
    @get:Rule val sysfs = TemporaryFolder()
    private val base = "/sys/class/strelay"
    private val fallback = "/sys/class/st_relay"

    private fun wire() = ZigbeeReadFixture().apply { version = "HELPER version=1.12.0 proto=1.12" }
    private fun ZigbeeReadFixture.reply(command: String, reply: String?) { replies[command] = reply?.toByteArray() }
    private fun ZigbeeReadFixture.count(selector: String, value: String) = reply("RELAYREAD $selector COUNT", "RELAYREAD $selector COUNT=$value\n")
    private fun ZigbeeReadFixture.value(selector: String, relay: Int, value: String) = reply("RELAYREAD $selector $relay", "RELAYREAD $selector RELAY=$relay VALUE=$value\n")
    private fun ZigbeeReadFixture.gpio(pin: Int, value: String = "?", prepared: String = "?") = reply("GPIOREAD $pin", "GPIOREAD $pin VALUE=$value PREPARED=$prepared\n")
    private fun controller(wire: ZigbeeReadFixture, root: RootShell = FakeRootShell(), primary: String? = base, fallbacks: List<String> = emptyList(), leds: Int? = null, appCanSu: Boolean = true) =
        RelayController(fakeProfile(appCanSu = appCanSu, relayBase = primary, relayBaseFallbacks = fallbacks, buttonLedGpioBase = leds), root, wire.client)

    private fun directController(wire: ZigbeeReadFixture, root: RootShell, primary: String? = base, writable: Boolean = true, readable: Boolean = true, appCanSu: Boolean = false): RelayController =
        RelayController(fakeProfile(appCanSu = appCanSu, relayBase = primary), root, wire.client, relayFile = { path ->
            object : File(sysfs.root, path.removePrefix("/sys/class/")) {
                override fun canWrite() = writable && super.canWrite()
                override fun canRead() = readable && super.canRead()
            }
        })

    @Test fun accessibleDeclaredRelaysWorkWithoutHelperOrRootAndReadFreshPhysicalState() {
        val nodes = sysfs.newFolder("strelay")
        val first = File(nodes, "relay1").apply { writeText("0\n") }
        val second = File(nodes, "relay2").apply { writeText("1\n") }
        val wire = wire().apply { missing = true }; val root = FakeRootShell(available = false)
        val relay = directController(wire, root)
        assertEquals(2, relay.count())
        assertEquals(false, relay.read(1)); assertEquals(true, relay.read(2))
        assertTrue(relay.set(1, true)); assertEquals("1", first.readText())
        second.writeText("0\n"); assertEquals(false, relay.read(2))
        first.writeText("unknown"); assertNull(relay.read(1))
        assertFalse(relay.set(0, true)); assertFalse(relay.set(3, true))
        first.delete(); first.mkdir(); assertFalse(relay.set(1, false)); assertNull(relay.read(1))
        assertTrue(root.ran.isEmpty()); assertTrue(root.outputRan.isEmpty()); assertEquals(0, root.availabilityChecks)
        assertTrue(wire.bytes.isEmpty())
    }

    // [openDenied] keeps every access check passing but sends the open to a directory, which the kernel
    // refuses for writing even as root: the kernfs case where the mode allows access and open() fails.
    private fun legacyShelly(wire: ZigbeeReadFixture, root: RootShell, openDenied: Boolean = false): RelayController =
        RelayController(BundledProfileFixtures.bundledById.getValue("shelly-wall-display").profile(), root, wire.client, relayFile = { path ->
            object : File(sysfs.root, path.removePrefix("/sys/devices/platform/")) {
                override fun toPath(): java.nio.file.Path = if (openDenied) sysfs.root.toPath() else super.toPath()
            }
        })

    @Test fun legacyShellyProfileDrivesOneRelayThroughTheAppWritableRedEnableNodeOnly() {
        val leds = sysfs.newFolder("leds")
        val red = File(leds, "red_enable").apply { writeText("0\n") }
        val others = listOf("green_enable", "gpio3_enable", "gpio4_enable", "gpio5_enable").map { File(leds, it).apply { writeText("0\n") } }
        val wire = wire().apply { missing = true }; val root = FakeRootShell(available = false)
        val relay = legacyShelly(wire, root)
        assertEquals(1, relay.count())
        assertEquals("0\n", red.readText())
        assertEquals(false, relay.read(1))
        assertTrue(relay.set(1, true)); assertEquals("1\n", red.readText()); assertEquals(true, relay.read(1))
        assertTrue(relay.set(1, false)); assertEquals("0\n", red.readText())
        assertFalse(relay.set(2, true)); assertNull(relay.read(2))
        others.forEach { assertEquals("0\n", it.readText()) }
        assertTrue(root.ran.isEmpty()); assertTrue(wire.bytes.isEmpty())

        // A read-back other than 0/1 still offers the relay, with its state unknown rather than OFF.
        red.writeText("enabled\n")
        assertEquals(1, legacyShelly(wire().apply { missing = true }, FakeRootShell(available = false)).count())
        assertNull(relay.read(1))

        // Access checks pass but the app's write open is refused: no relay, and neither the helper nor root is asked.
        red.writeText("0\n")
        val lockedWire = wire(); val lockedRoot = FakeRootShell()
        val locked = legacyShelly(lockedWire, lockedRoot, openDenied = true)
        assertTrue(File(leds, "red_enable").canWrite())
        assertEquals(0, locked.count()); assertFalse(locked.set(1, true)); assertNull(locked.read(1))
        assertEquals("0\n", red.readText()); assertTrue(lockedRoot.ran.isEmpty()); assertTrue(lockedWire.bytes.isEmpty())

        // A legacy model without the node offers none, and a write after the node vanished never creates it.
        red.delete()
        assertEquals(0, legacyShelly(wire().apply { missing = true }, FakeRootShell(available = false)).count())
        assertFalse(relay.set(1, true)); assertFalse(red.exists())
    }

    @Test fun declaredRelayCountHidesNodesAboveIt() {
        val nodes = sysfs.newFolder("st_relay")
        (1..4).forEach { File(nodes, "relay$it").writeText("0\n") }
        File(nodes, "relay3").writeText("phantom\n")
        val root = FakeRootShell(available = false)
        val direct = RelayController(fakeProfile(relayBase = fallback, relayCount = 2), root, wire().apply { missing = true }.client,
            relayFile = { path -> File(sysfs.root, path.removePrefix("/sys/class/")) })
        assertEquals(2, direct.count())
        assertFalse(direct.set(3, true)); assertNull(direct.read(3)); assertEquals("phantom\n", File(nodes, "relay3").readText())
        assertTrue(direct.set(2, true)); assertEquals("1", File(nodes, "relay2").readText())
        val helperRoot = FakeRootShell()
        val helper = RelayController(fakeProfile(appCanSu = true, relayBase = fallback, relayCount = 2), helperRoot, wire().apply { count("ST_RELAY", "4") }.client)
        assertEquals(2, helper.count()); assertFalse(helper.set(4, true)); assertTrue(helperRoot.ran.isEmpty())
        assertEquals(1, RelayController(fakeProfile(appCanSu = true, relayBase = fallback, relayCount = 2), FakeRootShell(), wire().apply { count("ST_RELAY", "1") }.client).count())
    }

    @Test fun readableOnlyDirectFallbackRequiresAppCanSuAndNeverOverridesKnownEmptyHelper() {
        val nodes = sysfs.newFolder("st_relay_ro")
        val relay1 = File(nodes, "relay1").apply { writeText("0\n") }
        File(nodes, "relay2").writeText("1\n")
        fun readOnlyRelay(appCanSu: Boolean, wire: ZigbeeReadFixture, root: FakeRootShell) = RelayController(
            fakeProfile(appCanSu = appCanSu, relayBase = fallback, relayCount = 2),
            root,
            wire.client,
            relayFile = { path ->
                object : File(sysfs.root, path.replace("/sys/class/st_relay", "st_relay_ro")) {
                    override fun canWrite() = false
                }
            },
        )
        // Without appCanSu, readable-only nodes stay closed when the helper is absent.
        val noSuRoot = FakeRootShell(available = false)
        val noSu = readOnlyRelay(appCanSu = false, wire = wire().apply { missing = true }, root = noSuRoot)
        assertEquals(0, noSu.count()); assertFalse(noSu.set(1, true)); assertTrue(noSuRoot.ran.isEmpty())

        // With appCanSu, a known-empty helper reply (COUNT=0) is authoritative and not overridden.
        val emptyRoot = FakeRootShell()
        val knownEmpty = readOnlyRelay(appCanSu = true, wire = wire().apply { count("ST_RELAY", "0") }, root = emptyRoot)
        assertEquals(0, knownEmpty.count()); assertTrue(emptyRoot.ran.isEmpty())

        // With appCanSu and an unavailable helper, readable-only nodes read directly and write via su,
        // even when a sparse node exists strictly above relayCount.
        File(nodes, "relay4").writeText("0\n")
        val suRoot = FakeRootShell()
        val suRelay = readOnlyRelay(appCanSu = true, wire = wire().apply { missing = true }, root = suRoot)
        assertEquals(2, suRelay.count())
        assertEquals(false, suRelay.read(1)); assertEquals(true, suRelay.read(2))
        assertTrue(suRoot.ran.isEmpty()); assertEquals(0, suRoot.availabilityChecks)
        assertTrue(suRelay.set(1, true))
        assertEquals(listOf("printf '%s' '1' > $fallback/relay1"), suRoot.ran)
        assertEquals("0\n", relay1.readText())

        // A gap inside the declared relay count (or when uncapped) still fails closed.
        val gapped = sysfs.newFolder("st_relay_gap")
        File(gapped, "relay1").writeText("0\n")
        File(gapped, "relay3").writeText("1\n")
        for (cap in listOf(null, 3)) {
            val relay = RelayController(
                fakeProfile(appCanSu = true, relayBase = fallback, relayCount = cap),
                FakeRootShell(),
                wire().apply { missing = true }.client,
                relayFile = { path -> File(sysfs.root, path.replace("/sys/class/st_relay", "st_relay_gap")) },
            )
            assertEquals("gap inside bound cap=$cap must fail closed", 0, relay.count())
        }

        // Uncapped > 16 contiguous nodes still fail closed, while capped discovery bounds first.
        val excess = sysfs.newFolder("st_relay_17")
        (1..17).forEach { File(excess, "relay$it").writeText("0\n") }
        val uncapped = RelayController(
            fakeProfile(appCanSu = true, relayBase = fallback, relayCount = null),
            FakeRootShell(),
            wire().apply { missing = true }.client,
            relayFile = { path -> File(sysfs.root, path.replace("/sys/class/st_relay", "st_relay_17")) },
        )
        assertEquals(0, uncapped.count())
        val capped = RelayController(
            fakeProfile(appCanSu = true, relayBase = fallback, relayCount = 2),
            FakeRootShell(),
            wire().apply { missing = true }.client,
            relayFile = { path -> File(sysfs.root, path.replace("/sys/class/st_relay", "st_relay_17")) },
        )
        assertEquals(2, capped.count())
    }

    @Test fun directAccessRequiresDeclaredSupportedBaseAndWritableReadableBinaryNodes() {
        val nodes = sysfs.newFolder("strelay")
        File(nodes, "relay1").writeText("0")
        File(nodes, "relay2").writeText("1")
        val custom = sysfs.newFolder("custom")
        File(custom, "relay1").writeText("0")
        for (primary in listOf(null, "/sys/class/custom", base)) {
            val wire = wire().apply { missing = true }; val root = FakeRootShell(available = false)
            val relay = directController(wire, root, primary, writable = false)
            assertEquals(0, relay.count()); assertFalse(relay.set(1, true)); assertNull(relay.read(1))
            assertEquals("0", File(nodes, "relay1").readText()); assertTrue(root.ran.isEmpty())
        }
        for (primary in listOf(null, "/sys/class/custom")) {
            val relay = directController(wire().apply { missing = true }, FakeRootShell(available = false), primary)
            assertEquals(0, relay.count()); assertFalse(relay.set(1, true))
        }
        assertEquals(0, directController(wire().apply { missing = true }, FakeRootShell(available = false), readable = false).count())
        File(nodes, "relay2").writeText("invalid")
        assertEquals(0, directController(wire().apply { missing = true }, FakeRootShell(available = false)).count())
    }

    @Test fun inaccessibleDirectNodesRetainHelperTopologyAndPrivilegedWrites() {
        val nodes = sysfs.newFolder("strelay")
        File(nodes, "relay1").writeText("0")
        val wire = wire().apply { count("STRELAY", "1"); value("STRELAY", 1, "1") }
        val root = FakeRootShell()
        val relay = directController(wire, root, writable = false, appCanSu = true)
        assertEquals(1, relay.count()); assertEquals(true, relay.read(1)); assertTrue(relay.set(1, true))
        assertEquals("0", File(nodes, "relay1").readText())
        assertEquals(listOf("printf '%s' '1' > $base/relay1"), root.ran)
    }

    @Test fun primaryAndFallbackOrderDeterminesBothCountAndWriteBase() {
        for (primary in listOf("0", "?", "1")) {
            val wire = wire().apply { count("STRELAY", primary); count("ST_RELAY", "2") }
            val first = File(sysfs.root, "strelay").apply { mkdirs() }
            val second = File(sysfs.root, "st_relay").apply { mkdirs() }
            File(first, "relay1").writeText("0"); File(second, "relay1").writeText("0"); File(second, "relay2").writeText("0")
            val root = object : RootShell {
                override fun available() = true
                override fun runOutput(cmd: String): String? = null
                override fun runBytes(cmd: String): ByteArray? = null
                override fun run(cmd: String): Boolean {
                    val process = ProcessBuilder("sh", "-c", cmd.replace("/sys/class/", "${sysfs.root.absolutePath}/")).start()
                    return process.waitFor() == 0
                }
            }
            val relay = controller(wire, root, fallbacks = listOf(fallback))
            assertEquals(if (primary == "1") 1 else 2, relay.count())
            assertTrue(relay.set(1, true))
            assertEquals(if (primary == "1") "1" else "0", File(first, "relay1").readText())
            assertEquals(if (primary == "1") "0" else "1", File(second, "relay1").readText())
            assertEquals(if (primary == "1") listOf("RELAYREAD STRELAY COUNT") else listOf("RELAYREAD STRELAY COUNT", "RELAYREAD ST_RELAY COUNT"), wire.bytes.map { it.second })
        }
    }

    @Test fun unknownTopologyIsRetriedAndSuccessfulTopologyIsCached() {
        val wire = wire().apply { count("STRELAY", "?"); count("ST_RELAY", "0") }
        val relay = controller(wire, fallbacks = listOf(fallback))
        assertEquals(0, relay.count())
        wire.count("STRELAY", "2")
        assertEquals(2, relay.count()); assertEquals(2, relay.count())
        assertEquals(listOf("RELAYREAD STRELAY COUNT", "RELAYREAD ST_RELAY COUNT", "RELAYREAD STRELAY COUNT"), wire.bytes.map { it.second })
    }

    @Test fun absenceIsCachedOnlyWhenEveryCandidateIsKnownEmpty() {
        val wire = wire().apply { count("STRELAY", "0"); count("ST_RELAY", "0") }
        val relay = controller(wire, fallbacks = listOf(fallback))
        repeat(3) { assertEquals(0, relay.count()) }
        assertEquals(2, wire.bytes.size)
    }

    @Test fun unsupportedCustomBaseIsUnavailableWithoutPathSubmissionOrRootFallback() {
        val wire = wire(); val root = FakeRootShell()
        val relay = controller(wire, root, primary = "/sys/class/custom")
        repeat(3) { assertEquals(0, relay.count()); assertNull(relay.read(1)); assertFalse(relay.set(1, true)) }
        assertTrue(wire.bytes.isEmpty()); assertTrue(root.ran.isEmpty()); assertTrue(root.outputRan.isEmpty())
    }

    @Test fun relayStateIsFreshWhileTopologyIsCachedAndUnknownIsNotOff() {
        val wire = wire().apply { count("STRELAY", "2"); value("STRELAY", 1, "1") }
        val root = FakeRootShell(); val relay = controller(wire, root)
        assertTrue(relay.available()); assertEquals(true, relay.read(1))
        wire.value("STRELAY", 1, "0"); assertEquals(false, relay.read(1))
        wire.value("STRELAY", 1, "?"); assertNull(relay.read(1)); assertFalse(relay.get(1))
        assertNull(relay.read(0)); assertNull(relay.read(3)); assertFalse(relay.set(3, true))
        assertEquals(1, wire.bytes.count { it.second.endsWith("COUNT") })
        assertEquals(4, wire.bytes.count { it.second == "RELAYREAD STRELAY 1" })
        assertTrue(root.outputRan.isEmpty()); assertTrue(root.ran.isEmpty())
    }

    @Test fun missingOldRefusedAndMalformedHelperNeverFallsBackToRoot() {
        for (mode in 0..3) {
            val wire = wire().apply {
                count("STRELAY", "2"); gpio(147, "1", "1")
                when (mode) {
                    0 -> missing = true
                    1 -> version = "HELPER version=1.10.0 proto=1.10"
                    2 -> { reply("RELAYREAD STRELAY COUNT", "ERR\n"); reply("GPIOREAD 147", "ERR\n") }
                    3 -> { reply("RELAYREAD STRELAY COUNT", "RELAYREAD STRELAY COUNT=02\n"); reply("GPIOREAD 147", "GPIOREAD 148 VALUE=1 PREPARED=1\n") }
                }
            }
            val root = FakeRootShell(); val relay = controller(wire, root, leds = 147)
            repeat(2) { assertEquals(0, relay.count()); assertNull(relay.read(1)); assertNull(relay.ledRead(0)); relay.warmUp() }
            assertTrue(root.ran.isEmpty()); assertTrue(root.outputRan.isEmpty()); assertTrue(root.isolatedOutputRan.isEmpty()); assertEquals(0, root.availabilityChecks)
        }
    }

    @Test fun explicitRelayWritesUseResolvedHelperTopologyAndKeepFailuresVisible() {
        val wire = wire().apply { count("STRELAY", "2") }; val root = FakeRootShell()
        val relay = controller(wire, root)
        assertTrue(relay.set(1, true)); assertTrue(relay.set(2, false))
        root.runResult = false; assertFalse(relay.set(1, false))
        assertEquals(listOf("printf '%s' '1' > $base/relay1", "printf '%s' '0' > $base/relay2", "printf '%s' '0' > $base/relay1"), root.ran)
        assertTrue(root.outputRan.isEmpty())
    }

    @Test fun declaredLedCountAndOutOfRangeAccessNeverProbeOrPrepareOtherPins() {
        val wire = wire(); val root = ActuatorRoot(); val relay = controller(wire, root, primary = null, leds = 147)
        assertEquals(4, relay.ledCount()); assertNull(relay.ledRead(-1)); assertNull(relay.ledRead(4))
        assertFalse(relay.ledSet(-1, true)); assertFalse(relay.ledSet(4, true))
        assertTrue(wire.bytes.isEmpty()); assertTrue(root.prepared.isEmpty()); assertTrue(root.writes.isEmpty())
    }

    @Test fun explicitLedWritesPrepareOnceAndFailedWriteWithdrawsTheProof() {
        val root = ActuatorRoot(); val relay = controller(wire(), root, primary = null, leds = 147)
        assertTrue(relay.ledSet(0, true)); assertTrue(relay.ledSet(0, false))
        assertEquals(listOf(147), root.prepared)
        root.writeOk = false; assertFalse(relay.ledSet(0, true))
        root.writeOk = true; assertTrue(relay.ledSet(0, true))
        assertEquals(listOf(147, 147), root.prepared)
        assertEquals(4, root.writes.size)
    }

    @Test fun failedPreparationIsRetryableAndRestartDoesNotInheritPreparation() {
        val root = ActuatorRoot().apply { prepareOk = false }
        val relay = controller(wire(), root, primary = null, leds = 147)
        assertFalse(relay.ledSet(0, true)); assertTrue(root.writes.isEmpty())
        root.prepareOk = true; assertTrue(relay.ledSet(0, true))
        assertTrue(controller(wire(), root, primary = null, leds = 147).ledSet(0, true))
        assertEquals(listOf(147, 147, 147), root.prepared)
    }

    @Test fun readingValueDoesNotSeedPreparationEvenWhenHelperReportsPrepared() {
        val wire = wire().apply { gpio(147, "1", "1") }; val root = ActuatorRoot()
        val relay = controller(wire, root, primary = null, leds = 147)
        repeat(3) { assertEquals(true, relay.ledRead(0)) }
        assertTrue(relay.ledSet(0, true)); assertEquals(listOf(147), root.prepared)
        wire.gpio(147, "0", "0"); assertEquals(false, relay.ledRead(0))
        wire.gpio(147, "?", "1"); assertNull(relay.ledRead(0))
    }

    @Test fun warmUpUsesOnlyIndependentPreparedProofAndLeavesOtherPinsLazy() {
        val wire = wire().apply { gpio(147, "1", "0"); gpio(148, "?", "1"); gpio(149, "0", "?"); gpio(150, "1", "1") }
        val root = ActuatorRoot(); val relay = controller(wire, root, primary = null, leds = 147)
        relay.warmUp()
        assertTrue(root.prepared.isEmpty()); assertTrue(root.writes.isEmpty())
        (0..3).forEach { assertTrue(relay.ledSet(it, true)) }
        assertEquals(listOf(147, 149), root.prepared)
        assertEquals(4, wire.bytes.size)
    }

    @Test fun failedAndThrowingWarmUpLeaveExplicitPreparationAvailable() {
        for (fail in listOf(false, true)) {
            val daemon = object : Daemon by FakeDaemon() {
                override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState? = if (fail) error("failed helper") else null
            }
            val root = ActuatorRoot(); val relay = RelayController(fakeProfile(buttonLedGpioBase = 147), root, daemon)
            relay.warmUp(); assertTrue(relay.ledSet(0, true)); assertTrue(relay.ledSet(0, false))
            assertEquals(listOf(147), root.prepared)
        }
    }

    @Test fun warmUpSharesFiveSecondsAndDoesNotAcceptAReplyAfterItsBudget() {
        var now = 0L
        val timeouts = mutableListOf<Long>(); val pins = mutableListOf<Int>()
        val daemon = object : Daemon by FakeDaemon() {
            override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState {
                pins += pin; timeouts += timeoutMs; now += timeoutMs * 1_000_000L
                return HelperGpioState(null, true)
            }
        }
        val root = ActuatorRoot()
        val relay = RelayController(fakeProfile(buttonLedGpioBase = 147), root, daemon, nowNs = { now })
        relay.warmUp()
        assertEquals(listOf(147, 148, 149, 150), pins)
        assertEquals(listOf(1_500L, 1_500L, 1_500L, 500L), timeouts)
        assertEquals(5_000_000_000L, now)
        assertTrue(relay.ledSet(2, true)); assertTrue(relay.ledSet(3, true))
        assertEquals(listOf(150), root.prepared)
    }

    @Test(timeout = 10_000) fun blockedTopologyAndStateReadsNeverHoldTheActuatorMonitor() {
        for (operation in listOf("count", "read", "ledRead")) {
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val root = ActuatorRoot()
            val daemon = object : Daemon by FakeDaemon() {
                override fun relayCount(relayClass: HelperRelayClass): Int? {
                    if (operation == "count") { entered.countDown(); release.await() }
                    return 1
                }
                override fun relayRead(relayClass: HelperRelayClass, relay: Int): Boolean? { entered.countDown(); release.await(); return true }
                override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState { entered.countDown(); release.await(); return HelperGpioState(true, true) }
            }
            val relay = RelayController(fakeProfile(appCanSu = true, relayBase = base, buttonLedGpioBase = 147), root, daemon)
            val worker = Thread { when (operation) { "count" -> relay.count(); "read" -> relay.read(1); else -> relay.ledRead(0) } }.apply { isDaemon = true; start() }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS)); assertTrue(ledSetWithin(relay))
                assertEquals(listOf(147), root.prepared)
            } finally { release.countDown(); worker.join(2_000) }
            assertFalse(worker.isAlive)
        }
    }

    @Test(timeout = 10_000) fun failedWriteOrPreparationWhileWarmUpIsBlockedCannotBeReprovedByItsStaleReply() {
        for (preparationFailure in listOf(false, true)) {
            val entered = CountDownLatch(1); val release = CountDownLatch(1)
            val daemon = object : Daemon by FakeDaemon() {
                override fun gpioRead(pin: Int, timeoutMs: Long): HelperGpioState {
                    if (pin == 147) { entered.countDown(); release.await() }
                    return HelperGpioState(null, pin == 147)
                }
            }
            val root = ActuatorRoot().apply { if (preparationFailure) prepareOk = false else writeOk = false }
            val relay = RelayController(fakeProfile(buttonLedGpioBase = 147), root, daemon)
            val worker = Thread { relay.warmUp() }.apply { isDaemon = true; start() }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS)); assertFalse(ledSetWithin(relay))
            } finally { release.countDown(); worker.join(2_000) }
            assertFalse(worker.isAlive)
            root.prepareOk = true; root.writeOk = true; assertTrue(relay.ledSet(0, true))
            assertEquals(listOf(147, 147), root.prepared)
        }
    }

    private fun ledSetWithin(relay: RelayController): Boolean {
        val executor = Executors.newSingleThreadExecutor()
        return try { executor.submit(Callable { relay.ledSet(0, true) }).get(2, TimeUnit.SECONDS) }
        finally { executor.shutdownNow() }
    }

    private class ActuatorRoot : RootShell by FakeRootShell() {
        var prepareOk = true; var writeOk = true
        val prepared = mutableListOf<Int>(); val writes = mutableListOf<Pair<String, String>>()
        override fun prepareOutputGpio(gpio: Int): Boolean { prepared += gpio; return prepareOk }
        override fun writeSysfs(path: String, value: String): Boolean { writes += path to value; return writeOk }
    }

    @Test fun gen2PowerOnModeReadsWritesAndPreservesSiblingChannelWithoutPassiveRoot() {
        val tmpDir = java.nio.file.Files.createTempDirectory("gen2-st-relay").toFile()
        try {
            val relay1 = java.io.File(tmpDir, "relay1").apply { writeText("0\n") }
            val relay2 = java.io.File(tmpDir, "relay2").apply { writeText("1\n") }
            val modeFile = java.io.File(tmpDir, "mode").apply { writeText("0,2\n") }
            // Read-only sysfs nodes simulate plain-cat readable, su-writable Gen 2 /sys/class/st_relay.
            // Use FakeRootShell (not ActuatorRoot) so the real RootShell.writeSysfs validator runs.
            val root = FakeRootShell()
            val gen2Profile = io.panelassistant.android.device.profile.BundledProfileFixtures.profile("nspanel-pro-gen2")
            val relay = RelayController(
                profile = gen2Profile,
                root = root,
                daemon = FakeDaemon(),
                relayFile = { path ->
                    val mapped = when {
                        path == "/sys/class/st_relay" -> tmpDir
                        path.startsWith("/sys/class/st_relay/") -> java.io.File(tmpDir, path.removePrefix("/sys/class/st_relay/"))
                        else -> java.io.File(path)
                    }
                    object : java.io.File(mapped.path) {
                        override fun canWrite() = false
                    }
                },
            )

            assertEquals(2, relay.count())
            assertEquals(listOf(RelayPowerOnMode.OFF, RelayPowerOnMode.STAY), relay.readPowerOnModes())
            assertEquals(RelayPowerOnMode.OFF, relay.readPowerOnMode(1))
            assertEquals(RelayPowerOnMode.STAY, relay.readPowerOnMode(2))
            assertTrue("passive discovery and mode reads never invoke root", root.ran.isEmpty())

            // Single-channel update preserves sibling channel (2 stays STAY while 1 becomes ON) through real RootShell.writeSysfs.
            assertTrue(relay.setPowerOnMode(1, RelayPowerOnMode.ON))
            assertEquals(listOf("printf '%s' '1,2' > /sys/class/st_relay/mode"), root.ran)

            // Idempotent bulk write of all channels validates existing 2-channel mode vector first.
            assertTrue(relay.setPowerOnModes(listOf(RelayPowerOnMode.STAY, RelayPowerOnMode.OFF)))
            assertEquals("printf '%s' '2,0' > /sys/class/st_relay/mode", root.ran.last())

            // Wrong channel count and out-of-range channel fail closed without writing.
            assertFalse(relay.setPowerOnModes(listOf(RelayPowerOnMode.OFF)))
            assertFalse(relay.setPowerOnMode(3, RelayPowerOnMode.ON))
            assertEquals(2, root.ran.size)

            // Partial discovery on Gen 2 (profile declares relay_count=2, only relay1 discovered,
            // AND live mode node holds a one-token value "0"): both setters refuse to emit a
            // one-token write because the full two-channel topology is not present.
            val partialDir = java.nio.file.Files.createTempDirectory("gen2-partial-relay").toFile()
            try {
                java.io.File(partialDir, "relay1").writeText("0\n")
                java.io.File(partialDir, "mode").writeText("0\n")
                val partialRoot = FakeRootShell()
                val partialRelay = RelayController(
                    profile = gen2Profile,
                    root = partialRoot,
                    daemon = FakeDaemon(),
                    relayFile = { path ->
                        val mapped = when {
                            path == "/sys/class/st_relay" -> partialDir
                            path.startsWith("/sys/class/st_relay/") -> java.io.File(partialDir, path.removePrefix("/sys/class/st_relay/"))
                            else -> java.io.File(path)
                        }
                        object : java.io.File(mapped.path) {
                            override fun canWrite() = false
                        }
                    },
                )
                assertEquals(1, partialRelay.count())
                assertEquals(null, partialRelay.readPowerOnModes())
                assertFalse(partialRelay.setPowerOnMode(1, RelayPowerOnMode.ON))
                assertFalse(partialRelay.setPowerOnModes(listOf(RelayPowerOnMode.ON)))
                assertTrue("partial Gen 2 discovery must never emit a one-token mode write", partialRoot.ran.isEmpty())
            } finally {
                partialDir.listFiles()?.forEach { it.delete() }
                partialDir.delete()
            }

            // Malformed mode node fails closed on read, single-channel update, and bulk write.
            modeFile.writeText("0,9\n")
            assertEquals(null, relay.readPowerOnModes())
            assertFalse(relay.setPowerOnMode(1, RelayPowerOnMode.OFF))
            assertFalse(relay.setPowerOnModes(listOf(RelayPowerOnMode.OFF, RelayPowerOnMode.OFF)))
            assertEquals(2, root.ran.size)

            // Missing mode node returns null and refuses writes.
            assertTrue(modeFile.delete())
            assertEquals(null, relay.readPowerOnModes())
            assertFalse(relay.setPowerOnModes(listOf(RelayPowerOnMode.OFF, RelayPowerOnMode.OFF)))
            assertEquals(2, root.ran.size)
        } finally {
            tmpDir.listFiles()?.forEach { it.setWritable(true); it.delete() }
            tmpDir.delete()
        }
    }

    @Test fun gen2QualifiedModeThroughHelperSeamSupportsPassiveReadsSiblingPreservationAndRefusesPartialOrUnpinnedTopology() {
        val gen2Profile = BundledProfileFixtures.profile("nspanel-pro-gen2")
        val fullDir = java.nio.file.Files.createTempDirectory("gen2-helper-full").toFile()
        val partialDir = java.nio.file.Files.createTempDirectory("gen2-helper-partial").toFile()
        try {
            val fullMode = File(fullDir, "mode").apply { writeText("0,2\n") }
            val fullWire = wire().apply { count("ST_RELAY", "2") }
            val fullRoot = FakeRootShell()
            val fullRelay = RelayController(
                profile = gen2Profile,
                root = fullRoot,
                daemon = fullWire.client,
                relayFile = { path ->
                    val mapped = when {
                        path == "/sys/class/st_relay" -> fullDir
                        path.startsWith("/sys/class/st_relay/") -> File(fullDir, path.removePrefix("/sys/class/st_relay/"))
                        else -> File(path)
                    }
                    object : File(mapped.path) {
                        override fun canWrite() = false
                    }
                },
            )
            assertEquals(2, fullRelay.count())
            assertEquals(listOf(RelayPowerOnMode.OFF, RelayPowerOnMode.STAY), fullRelay.readPowerOnModes())
            assertEquals(RelayPowerOnMode.OFF, fullRelay.readPowerOnMode(1))
            assertEquals(RelayPowerOnMode.STAY, fullRelay.readPowerOnMode(2))
            assertTrue("passive helper discovery and mode reads never invoke root", fullRoot.ran.isEmpty())
            assertTrue(fullRoot.outputRan.isEmpty())
            assertEquals(0, fullRoot.availabilityChecks)
            assertEquals(listOf("RELAYREAD ST_RELAY COUNT"), fullWire.bytes.map { it.second })

            // Single-channel update preserves sibling channel 1 (OFF) when updating channel 2 to ON,
            // and bulk write validates the live 2-channel vector before writing.
            assertTrue(fullRelay.setPowerOnMode(2, RelayPowerOnMode.ON))
            assertTrue(fullRelay.setPowerOnModes(listOf(RelayPowerOnMode.STAY, RelayPowerOnMode.OFF)))
            assertEquals(
                listOf(
                    "printf '%s' '0,1' > /sys/class/st_relay/mode",
                    "printf '%s' '2,0' > /sys/class/st_relay/mode",
                ),
                fullRoot.ran,
            )
            assertEquals("0,2\n", fullMode.readText())

            // Partial helper discovery (COUNT=1) with one-token live mode "0" fails closed without writes.
            val partialMode = File(partialDir, "mode").apply { writeText("0\n") }
            val partialWire = wire().apply { count("ST_RELAY", "1") }
            val partialRoot = FakeRootShell()
            val partialRelay = RelayController(
                profile = gen2Profile,
                root = partialRoot,
                daemon = partialWire.client,
                relayFile = { path ->
                    val mapped = when {
                        path == "/sys/class/st_relay" -> partialDir
                        path.startsWith("/sys/class/st_relay/") -> File(partialDir, path.removePrefix("/sys/class/st_relay/"))
                        else -> File(path)
                    }
                    object : File(mapped.path) {
                        override fun canWrite() = false
                    }
                },
            )
            assertEquals(1, partialRelay.count())
            assertNull(partialRelay.readPowerOnModes())
            assertNull(partialRelay.readPowerOnMode(1))
            assertFalse(partialRelay.setPowerOnMode(1, RelayPowerOnMode.ON))
            assertFalse(partialRelay.setPowerOnModes(listOf(RelayPowerOnMode.ON)))
            assertTrue(partialRoot.ran.isEmpty())
            assertEquals("0\n", partialMode.readText())

            // An unpinned profile (relayCount = null) or wrong relay base fails closed even with id nspanel-pro-gen2.
            val unpinnedRoot = FakeRootShell()
            val unpinned = RelayController(
                profile = fakeProfile(id = "nspanel-pro-gen2", appCanSu = true, relayBase = "/sys/class/st_relay", relayCount = null),
                root = unpinnedRoot,
                daemon = wire().apply { count("ST_RELAY", "2") }.client,
                relayFile = { path ->
                    val mapped = when {
                        path == "/sys/class/st_relay" -> fullDir
                        path.startsWith("/sys/class/st_relay/") -> File(fullDir, path.removePrefix("/sys/class/st_relay/"))
                        else -> File(path)
                    }
                    object : File(mapped.path) {
                        override fun canWrite() = false
                    }
                },
            )
            assertEquals(2, unpinned.count())
            assertNull(unpinned.readPowerOnModes())
            assertFalse(unpinned.setPowerOnMode(1, RelayPowerOnMode.ON))
            assertFalse(unpinned.setPowerOnModes(listOf(RelayPowerOnMode.ON, RelayPowerOnMode.OFF)))
            assertTrue(unpinnedRoot.ran.isEmpty())

            val wrongBaseRoot = FakeRootShell()
            val wrongBase = RelayController(
                profile = fakeProfile(id = "nspanel-pro-gen2", appCanSu = true, relayBase = "/sys/class/strelay", relayCount = 2),
                root = wrongBaseRoot,
                daemon = wire().apply { count("STRELAY", "2") }.client,
                relayFile = { path ->
                    val mapped = when {
                        path == "/sys/class/strelay" -> fullDir
                        path.startsWith("/sys/class/strelay/") -> File(fullDir, path.removePrefix("/sys/class/strelay/"))
                        else -> File(path)
                    }
                    object : File(mapped.path) {
                        override fun canWrite() = false
                    }
                },
            )
            assertEquals(2, wrongBase.count())
            assertNull(wrongBase.readPowerOnModes())
            assertFalse(wrongBase.setPowerOnMode(1, RelayPowerOnMode.ON))
            assertTrue(wrongBaseRoot.ran.isEmpty())

            // Unqualified 2-relay strelay profiles (such as Shelly X2i) stay refused even with a valid mode file.
            val shellyRoot = FakeRootShell(available = false)
            File(fullDir, "relay1").writeText("0\n")
            File(fullDir, "relay2").writeText("1\n")
            val shelly = RelayController(
                profile = BundledProfileFixtures.profile("shelly-wall-display-x2i"),
                root = shellyRoot,
                daemon = wire().apply { missing = true }.client,
                relayFile = { path ->
                    when {
                        path == "/sys/class/strelay" -> fullDir
                        path.startsWith("/sys/class/strelay/") -> File(fullDir, path.removePrefix("/sys/class/strelay/"))
                        else -> File(path)
                    }
                },
            )
            assertEquals(2, shelly.count())
            assertNull(shelly.readPowerOnModes())
            assertFalse(shelly.setPowerOnMode(1, RelayPowerOnMode.ON))
            assertFalse(shelly.setPowerOnModes(listOf(RelayPowerOnMode.ON, RelayPowerOnMode.OFF)))
            assertEquals("0,2\n", fullMode.readText())
            assertTrue(shellyRoot.ran.isEmpty())
        } finally {
            fullDir.deleteRecursively()
            partialDir.deleteRecursively()
        }
    }

    @Test fun s9eRefusesPowerOnModeOnPartialAndFullDiscoveryAcrossBothReportedLayouts() {
        val s9eProfile = BundledProfileFixtures.profile("s9e")

        // Exercise both reported S9E sysfs layouts (primary /sys/class/strelay and fallback /sys/class/st_relay),
        // through both the production helper seam and direct readable-only sysfs discovery.
        for ((layoutBase, selector) in listOf("/sys/class/strelay" to "STRELAY", "/sys/class/st_relay" to "ST_RELAY")) {
            for (useHelper in listOf(true, false)) {
                // 1) Partial one-relay discovery with synthetic single-token mode "0": must refuse read & both setters.
                val partialDir = java.nio.file.Files.createTempDirectory("s9e-partial-$selector-$useHelper").toFile()
                try {
                    if (!useHelper) File(partialDir, "relay1").writeText("0\n")
                    val modeFile = File(partialDir, "mode").apply { writeText("0\n") }
                    val wire = wire().apply {
                        if (useHelper) {
                            if (selector == "STRELAY") {
                                count("STRELAY", "1")
                            } else {
                                count("STRELAY", "0")
                                count("ST_RELAY", "1")
                            }
                        } else {
                            missing = true
                        }
                    }
                    val root = FakeRootShell()
                    val absentDir = File(partialDir, "absent")
                    val relay = RelayController(
                        profile = s9eProfile,
                        root = root,
                        daemon = wire.client,
                        relayFile = { path ->
                            val mapped = when {
                                path == layoutBase -> partialDir
                                path.startsWith("$layoutBase/") -> File(partialDir, path.removePrefix("$layoutBase/"))
                                else -> absentDir
                            }
                            object : File(mapped.path) {
                                override fun canWrite() = false
                            }
                        },
                    )
                    val ctx = "layout=$layoutBase helper=$useHelper partial"
                    assertEquals(ctx, 1, relay.count())
                    if (useHelper) {
                        val expectedQueries = if (selector == "STRELAY") {
                            listOf("RELAYREAD STRELAY COUNT")
                        } else {
                            listOf("RELAYREAD STRELAY COUNT", "RELAYREAD ST_RELAY COUNT")
                        }
                        assertEquals(ctx, expectedQueries, wire.bytes.map { it.second })
                    } else {
                        assertTrue(ctx, wire.bytes.isEmpty())
                    }
                    assertNull(ctx, relay.readPowerOnModes())
                    assertNull(ctx, relay.readPowerOnMode(1))
                    assertFalse(ctx, relay.setPowerOnMode(1, RelayPowerOnMode.ON))
                    assertFalse(ctx, relay.setPowerOnModes(listOf(RelayPowerOnMode.ON)))
                    assertTrue("$ctx must never invoke root", root.ran.isEmpty())
                    assertTrue("$ctx must never run root output", root.outputRan.isEmpty())
                    assertEquals("$ctx must not check root availability passively", 0, root.availabilityChecks)
                    assertEquals(ctx, "0\n", modeFile.readText())
                } finally {
                    partialDir.deleteRecursively()
                }

                // 2) Complete two-relay discovery with synthetic two-token mode "0,2": normal relay switching
                // works and excess nodes above 2 are capped, while unqualified power-on mode stays refused.
                val fullDir = java.nio.file.Files.createTempDirectory("s9e-full-$selector-$useHelper").toFile()
                try {
                    if (!useHelper) {
                        File(fullDir, "relay1").writeText("0\n")
                        File(fullDir, "relay2").writeText("1\n")
                        File(fullDir, "relay3").writeText("0\n")
                    }
                    val modeFile = File(fullDir, "mode").apply { writeText("0,2\n") }
                    val wire = wire().apply {
                        if (useHelper) {
                            if (selector == "STRELAY") {
                                count("STRELAY", "4")
                                value("STRELAY", 1, "0")
                                value("STRELAY", 2, "1")
                            } else {
                                count("STRELAY", "0")
                                count("ST_RELAY", "4")
                                value("ST_RELAY", 1, "0")
                                value("ST_RELAY", 2, "1")
                            }
                        } else {
                            missing = true
                        }
                    }
                    val root = FakeRootShell()
                    val absentDir = File(fullDir, "absent")
                    val relay = RelayController(
                        profile = s9eProfile,
                        root = root,
                        daemon = wire.client,
                        relayFile = { path ->
                            val mapped = when {
                                path == layoutBase -> fullDir
                                path.startsWith("$layoutBase/") -> File(fullDir, path.removePrefix("$layoutBase/"))
                                else -> absentDir
                            }
                            object : File(mapped.path) {
                                override fun canWrite() = false
                            }
                        },
                    )
                    val ctx = "layout=$layoutBase helper=$useHelper full"
                    assertEquals(ctx, 2, relay.count())
                    assertEquals(ctx, false, relay.read(1))
                    assertEquals(ctx, true, relay.read(2))
                    assertNull(ctx, relay.read(3))
                    assertNull(ctx, relay.readPowerOnModes())
                    assertNull(ctx, relay.readPowerOnMode(1))
                    assertNull(ctx, relay.readPowerOnMode(2))
                    assertFalse(ctx, relay.setPowerOnMode(1, RelayPowerOnMode.ON))
                    assertFalse(ctx, relay.setPowerOnModes(listOf(RelayPowerOnMode.ON, RelayPowerOnMode.OFF)))
                    assertTrue("$ctx passive reads and refused mode writes never invoke root", root.ran.isEmpty())
                    assertEquals(0, root.availabilityChecks)
                    assertEquals(ctx, "0,2\n", modeFile.readText())
                    assertTrue(ctx, relay.set(1, true))
                    assertFalse(ctx, relay.set(3, true))
                    assertEquals(ctx, listOf("printf '%s' '1' > $layoutBase/relay1"), root.ran)
                } finally {
                    fullDir.deleteRecursively()
                }
            }
        }
        assertEquals("shipped s9e profile must declare its two physical relays", 2, s9eProfile.relayCount)
    }
}
