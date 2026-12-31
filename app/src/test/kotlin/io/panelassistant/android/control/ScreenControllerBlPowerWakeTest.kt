package io.panelassistant.android.control

import io.panelassistant.android.device.ScreenOff
import io.panelassistant.android.platform.CheckedRootShell
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.platform.RootRunOutcome
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.CompanionHelperProtocol
import io.panelassistant.android.util.HelperBootstrapReply
import io.panelassistant.android.util.HelperCommandSession
import io.panelassistant.android.util.HelperCommandTransport
import io.panelassistant.android.util.IdentityAdmittingHelperClient
import io.panelassistant.android.util.MonotonicDeadline
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused wake and replacement-safety tests for unrooted/helperless `bl_power` panels versus
 * processes that actually hold or inherit a `bl_power = 4` off.
 */
class ScreenControllerBlPowerWakeTest {

    @Test fun unrootedHelperlessBlPowerAcceptsLitBrightnessAndWakesFromDegradedBrightnessZeroOff() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            val localBacklight = FakeBacklight(level = 150)
            val localTap = FakeWakeTap()
            val saved = InMemoryDisplacedScreenTimeout()
            val sc = ScreenController(
                localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
                FakeDaemon(available = false), localTap, route, displacedTimeout = saved,
            )
            BuiltinDashboard.onScreenAwake(true)
            try {
                // Lit panel before any off: HA brightness (ensureOn(180)) and bare ensureOn() both succeed.
                assertEquals("$route: lit ensureOn(180)", WakeOutcome.ALREADY_ON, sc.ensureOn(180))
                assertTrue("$route: explicit brightness writes", sc.applyExplicitBrightness(180) { localBacklight.setBrightness(it); true })
                assertEquals(180, localBacklight.level)
                assertEquals("$route: lit bare ensureOn()", WakeOutcome.ALREADY_ON, sc.ensureOn())
                assertFalse(saved.displacedBlPowerOff)

                // Degraded brightness-zero Off -> HA On wakes cleanly.
                assertEquals(SleepOutcome.APPLIED, sc.sleep())
                assertEquals(ScreenOff.BRIGHTNESS_ZERO, sc.routeSelection().selected)
                assertEquals(0, localBacklight.level)
                assertTrue(localTap.armed)
                assertFalse(BuiltinDashboard.screenAwakeNow)
                assertFalse(saved.displacedBlPowerOff)

                assertEquals("$route: HA On wakes cleanly", WakeOutcome.WOKEN, sc.ensureOn())
                assertEquals(180, localBacklight.level)
                assertFalse(sc.isIntendedOff())
                assertFalse(localTap.armed)
                assertTrue(BuiltinDashboard.screenAwakeNow)

                // Degraded brightness-zero Off -> local WakeTap wakes cleanly.
                var tapWakes = 0
                sc.onWakeByTap = { tapWakes++ }
                assertEquals(SleepOutcome.APPLIED, sc.sleep())
                assertEquals(0, localBacklight.level)
                assertTrue(localTap.armed)
                assertFalse(BuiltinDashboard.screenAwakeNow)

                localTap.fireTap()
                assertEquals("$route: tap wake callback fires", 1, tapWakes)
                assertEquals(180, localBacklight.level)
                assertFalse(sc.isIntendedOff())
                assertFalse(localTap.armed)
                assertTrue(BuiltinDashboard.screenAwakeNow)
            } finally {
                BuiltinDashboard.onScreenAwake(true)
            }
        }
    }

    @Test fun replacedProcessAfterBlPowerOffStillRejectsUnprovenOnOnAtAndDegradedOffWake() {
        var blPower = 0
        var helperPresent = true
        val saved = InMemoryDisplacedScreenTimeout()
        val daemon = object : Daemon {
            override fun available() = helperPresent
            override fun send(cmd: String): String? {
                if (!helperPresent) return null
                return when (cmd) {
                    "BLPOWER" -> blPower.toString()
                    "SCREEN OFF" -> { blPower = 4; "OK" }
                    "SCREEN ON" -> { blPower = 0; "OK" }
                    else -> null
                }
            }
            override fun sendLong(cmd: String, timeoutMs: Long) = error("unused")
            override fun sendBytes(cmd: String): ByteArray? = null
        }

        // Process 1 powers bl_power off (durably recording displacedBlPowerOff) and dies while helper vanishes.
        val sc1 = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, FakeWakeTap(), ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )
        assertEquals(SleepOutcome.APPLIED, sc1.sleep())
        assertEquals(4, blPower)
        assertTrue(saved.displacedBlPowerOff)

        helperPresent = false
        val tap2 = FakeWakeTap()
        val backlight2 = FakeBacklight(level = 150)
        val sc2 = ScreenController(
            backlight2, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            daemon, tap2, ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn())
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn(180))
        assertEquals(4, blPower)

        // Even a degraded brightness-zero Off in Process 2 must not disarm touch while bl_power=4.
        assertEquals(SleepOutcome.APPLIED, sc2.sleep())
        assertEquals(0, backlight2.level)
        assertTrue(tap2.armed)
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn())
        assertTrue(sc2.isIntendedOff())
        assertTrue(tap2.armed)
        assertEquals(4, blPower)

        // Once the helper returns, wake confirms bl_power=0 and clears the durable off record.
        helperPresent = true
        assertEquals(WakeOutcome.WOKEN, sc2.ensureOn())
        assertEquals(0, blPower)
        assertFalse(saved.displacedBlPowerOff)
        assertFalse(sc2.isIntendedOff())
        assertFalse(tap2.armed)
    }

    @Test fun helperClientPersistsBlPowerOffBeforeSubmitAndSurvivesLostReplyWithoutPing() {
        var blPower = 0
        var socketReachable = true
        var markerPersistedBeforeScreenOff = false
        val commands = mutableListOf<String>()
        val saved = InMemoryDisplacedScreenTimeout()
        val transport = object : HelperCommandTransport {
            override fun open(): HelperCommandSession? = if (!socketReachable) null else session()
            override fun open(deadline: MonotonicDeadline): HelperCommandSession? = open()
            private fun session(): HelperCommandSession = object : HelperCommandSession {
                override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply =
                    if (command == "VERSION") HelperBootstrapReply.Line("HELPER version=1.25.0 proto=1.25")
                    else HelperBootstrapReply.Missing
                override fun send(cmd: String): String? {
                    commands += cmd
                    return null // PING and BLPOWER both fail/time out
                }
                override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
                    commands += cmd
                    if (cmd == "SCREEN OFF") {
                        markerPersistedBeforeScreenOff = saved.displacedBlPowerOff
                        blPower = 4
                        return DaemonLongResult.Indeterminate
                    }
                    return DaemonLongResult.Indeterminate
                }
                override fun sendFile(cmd: String, source: File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
                override fun sendBytes(cmd: String, maxBytes: Long): ByteArray? = null
                override fun readLogcatLine(): String? = null
                override fun backupCompanion(packageName: String, cacheDir: File, timeoutMs: Long, hold: Boolean) =
                    CompanionHelperProtocol.BackupResult.Indeterminate
                override fun restoreCompanion(
                    packageName: String,
                    files: Map<String, File>,
                    timeoutMs: Long,
                    expected: CompanionHelperProtocol.LiveDigest?,
                ) = CompanionHelperProtocol.RestoreResult.INDETERMINATE
                override fun close() = Unit
            }
        }
        val client = IdentityAdmittingHelperClient(transport, nowNs = { 0L })
        val tap1 = FakeWakeTap()
        val sc1 = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            client, tap1, ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )

        // Even though PING would fail, sendChecked persists displacedBlPowerOff BEFORE writing SCREEN OFF,
        // never sends PING, and keeps the marker when SCREEN OFF applies with a lost reply (Indeterminate).
        assertEquals(SleepOutcome.APPLIED, sc1.sleep())
        assertEquals(4, blPower)
        assertFalse("sleep must not probe PING before SCREEN OFF", "PING" in commands)
        assertTrue("SCREEN OFF must be submitted via sendChecked", "SCREEN OFF" in commands)
        assertTrue("marker must already be persisted before SCREEN OFF submits", markerPersistedBeforeScreenOff)
        assertTrue("lost-reply SCREEN OFF must retain durable marker", saved.displacedBlPowerOff)

        // Replacement process with helper gone still refuses unproven wake.
        socketReachable = false
        val tap2 = FakeWakeTap()
        val sc2 = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            client, tap2, ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn())
        assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn(180))
        assertEquals(4, blPower)
    }

    @Test fun helperClientNotSubmittedNeverWritesMarkerAndSaveFailurePreventsScreenOffSubmission() {
        var socketReachable = false
        var savesWork = true
        var saveAttempts = 0
        var blPower = 0
        val longSent = mutableListOf<String>()
        val saved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override var displacedBlPowerOff = false
            override fun recordDisplacedOnLevel(level: Int): Boolean {
                if (!savesWork) return false
                displacedOnLevel = level
                return true
            }
            override fun recordDisplacedBlPowerOff(off: Boolean): Boolean {
                saveAttempts++
                if (!savesWork) return false
                displacedBlPowerOff = off
                return true
            }
        }
        val transport = object : HelperCommandTransport {
            override fun open(): HelperCommandSession? = if (!socketReachable) null else session()
            override fun open(deadline: MonotonicDeadline): HelperCommandSession? = open()
            private fun session(): HelperCommandSession = object : HelperCommandSession {
                override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply =
                    if (command == "VERSION") HelperBootstrapReply.Line("HELPER version=1.25.0 proto=1.25")
                    else HelperBootstrapReply.Missing
                override fun send(cmd: String): String? = if (cmd == "BLPOWER") blPower.toString() else null
                override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
                    longSent += cmd
                    if (cmd == "SCREEN OFF") blPower = 4
                    return DaemonLongResult.Reply("OK")
                }
                override fun sendFile(cmd: String, source: File, timeoutMs: Long) = DaemonStreamResult.NotSubmitted
                override fun sendBytes(cmd: String, maxBytes: Long): ByteArray? = null
                override fun readLogcatLine(): String? = null
                override fun backupCompanion(packageName: String, cacheDir: File, timeoutMs: Long, hold: Boolean) =
                    CompanionHelperProtocol.BackupResult.Indeterminate
                override fun restoreCompanion(
                    packageName: String,
                    files: Map<String, File>,
                    timeoutMs: Long,
                    expected: CompanionHelperProtocol.LiveDigest?,
                ) = CompanionHelperProtocol.RestoreResult.INDETERMINATE
                override fun close() = Unit
            }
        }
        val client = IdentityAdmittingHelperClient(transport, nowNs = { 0L })
        val backlight = FakeBacklight(level = 150)
        val tap = FakeWakeTap()
        val sc = ScreenController(
            backlight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
            client, tap, ScreenOff.DAEMON_BLPOWER, displacedTimeout = saved,
        )

        // 1. No helper socket (NotSubmitted): never touches bl_power marker and wakes cleanly.
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(0, saveAttempts)
        assertFalse(saved.displacedBlPowerOff)
        assertTrue(longSent.isEmpty())
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertEquals(150, backlight.level)
        assertFalse(tap.armed)

        // 2. Helper socket opens, but durable marker save fails: SCREEN OFF must never be submitted.
        socketReachable = true
        savesWork = false
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertEquals(1, saveAttempts)
        assertTrue("unsaved marker must abort before submitting SCREEN OFF", longSent.isEmpty())
        assertEquals("bl_power must stay on when save fails", 0, blPower)
        assertFalse(saved.displacedBlPowerOff)
    }

    @Test fun suRunCheckedPersistsBeforeLaunchRefusesUnsavedOffAndKeepsMarkerOnLostReply() {
        var savesWork = false
        var blPower = 0
        var markerBeforeRun = false
        val ran = mutableListOf<String>()
        val saved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override var displacedBlPowerOff = false
            override fun recordDisplacedOnLevel(level: Int): Boolean {
                if (!savesWork) return false
                displacedOnLevel = level
                return true
            }
            override fun recordDisplacedBlPowerOff(off: Boolean): Boolean {
                if (!savesWork) return false
                displacedBlPowerOff = off
                return true
            }
        }
        val root = object : RootShell, CheckedRootShell {
            override fun available() = true
            override fun observedUsable() = false // models first su call before any earlier su proof
            override fun run(cmd: String): Boolean = false
            override fun runChecked(cmd: String, beforeSubmit: () -> Boolean): RootRunOutcome {
                if (!beforeSubmit()) return RootRunOutcome.NO_LAUNCH
                ran += cmd
                markerBeforeRun = saved.displacedBlPowerOff
                if ("echo 4" in cmd) blPower = 4
                return RootRunOutcome.RAN_FAILED // lost reply after writing bl_power=4
            }
            override fun runOutput(cmd: String): String? = null
            override fun runBytes(cmd: String): ByteArray? = null
        }
        val tap = FakeWakeTap()
        val sc = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), root,
            FakeDaemon(available = false), tap, ScreenOff.SU_BLPOWER, displacedTimeout = saved,
        )

        // 1. Storage refuses commit: su bl_power=4 must not launch at all.
        assertEquals(SleepOutcome.REFUSED, sc.sleep())
        assertTrue("unsaved marker must block su bl_power off", ran.isEmpty())
        assertEquals(0, blPower)

        // 2. Storage commits, su writes bl_power=4 and loses reply (RAN_FAILED): marker persisted before
        //    launch, survives degradation, and wake refuses to disarm touch without bl_power confirmation.
        savesWork = true
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, ran.size)
        assertTrue("marker must be persisted before su runs", markerBeforeRun)
        assertEquals(4, blPower)
        assertTrue(saved.displacedBlPowerOff)
        assertTrue(tap.armed)

        assertEquals(WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
        assertTrue(sc.isIntendedOff())
        assertTrue(tap.armed)
    }

    @Test fun suShellRetainsBlPowerMarkerWhenPersistentShellLosesReplyAndOneShotFailsLaunch() {
        var blPower = 0
        var allowOneShotLaunch = true
        val shells = mutableListOf<Process>()
        val su = SuShell(
            launch = { argv ->
                when {
                    argv.contentEquals(arrayOf("su")) -> {
                        // Interactive persistent shell that executes `echo 4 > bl_power`, then drops stdout
                        // (lost reply) without printing the sentinel, forcing SuShell to retry via one-shot.
                        val toShell = PipedOutputStream()
                        val shellIn = PipedInputStream(toShell)
                        val fromShell = PipedOutputStream()
                        val appIn = PipedInputStream(fromShell)
                        var alive = true
                        val worker = Thread {
                            runCatching {
                                shellIn.bufferedReader().forEachLine { line ->
                                    if ("echo 4" in line && "bl_power" in line) {
                                        blPower = 4
                                        allowOneShotLaunch = false
                                        alive = false
                                        fromShell.close()
                                        return@forEachLine
                                    }
                                    val sentinel = line.substringAfter("; echo ").substringBefore(":$?")
                                    fromShell.write("$sentinel:0\n".toByteArray())
                                    fromShell.flush()
                                }
                            }
                        }.apply { isDaemon = true; start() }
                        object : Process() {
                            override fun getOutputStream(): OutputStream = toShell
                            override fun getInputStream(): InputStream = appIn
                            override fun getErrorStream(): InputStream = InputStream.nullInputStream()
                            override fun waitFor(): Int { worker.join(); return 1 }
                            override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 1
                            override fun isAlive(): Boolean = alive
                            override fun destroy() {
                                alive = false
                                runCatching { fromShell.close() }
                                runCatching { shellIn.close() }
                            }
                        }.also { shells += it }
                    }
                    argv.size == 3 && argv[0] == "su" && argv[1] == "-c" && argv[2] == "true" && allowOneShotLaunch ->
                        exitedProcess(0)
                    else -> throw IOException("Cannot run program \"su\": error=2, No such file or directory")
                }
            },
            nowMs = { 0L },
            sleepMs = {},
        )
        val saved = InMemoryDisplacedScreenTimeout()
        val tap1 = FakeWakeTap()
        val sc1 = ScreenController(
            FakeBacklight(level = 150), FakeScreenPower(), su,
            FakeDaemon(available = false), tap1, ScreenOff.SU_BLPOWER, displacedTimeout = saved,
        )
        try {
            // Prime persistent shell via a harmless root action, then sleep: piped(cmd) flushes bl_power=4,
            // loses reply, and the fallback one-shot fails launch with ENOENT. SuShell must preserve
            // uncertainty as RAN_FAILED rather than NO_LAUNCH so displacedBlPowerOff survives.
            assertTrue(su.run("true"))
            assertEquals(SleepOutcome.APPLIED, sc1.sleep())
            assertEquals(4, blPower)
            assertTrue("durable bl_power off marker must survive lost piped reply + one-shot ENOENT", saved.displacedBlPowerOff)
            assertEquals(WakeOutcome.ACTUATION_FAILED, sc1.ensureOn())
            assertTrue(sc1.isIntendedOff())
            assertTrue(tap1.armed)

            // Replacement process with su gone still refuses unproven wake and brightness-only ON.
            val tap2 = FakeWakeTap()
            val sc2 = ScreenController(
                FakeBacklight(level = 150), FakeScreenPower(), su,
                FakeDaemon(available = false), tap2, ScreenOff.SU_BLPOWER, displacedTimeout = saved,
            )
            assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn())
            assertEquals(WakeOutcome.ACTUATION_FAILED, sc2.ensureOn(180))
            assertEquals(4, blPower)
        } finally {
            shells.forEach { it.destroy() }
        }
    }

    @Test fun suShellPreservesUncertaintyAcrossOneShotDialectsAndSkipsUnusableProbeOnlyRuns() {
        // Direct classification rule: once the command was submitted, a later launch refusal cannot return NO_LAUNCH.
        assertEquals(
            RootRunOutcome.RAN_FAILED,
            classifyRootRun(ran = false, launchCreatedNoProcess = true, rootKnownUnusable = true, commandSubmitted = true),
        )

        // Part 1: One-shot dialect 0 launches cmd (sets bl_power=4 and exits 1), then dialect 1 throws ENOENT.
        var blPower = 0
        val dialectSu = SuShell(
            launch = { argv ->
                when {
                    argv.contentEquals(arrayOf("su", "-c", "true")) || argv.contentEquals(arrayOf("su", "0", "sh", "-c", "true")) ->
                        exitedProcess(1) // form probe fails without launching cmd, so piped() falls back to oneShotRun(cmd)
                    argv.size == 3 && argv[0] == "su" && argv[1] == "-c" -> {
                        if ("echo 4" in argv[2]) blPower = 4
                        exitedProcess(1)
                    }
                    else -> throw IOException("Cannot run program \"su\": error=2, No such file or directory")
                }
            },
            nowMs = { 0L },
            sleepMs = {},
        )
        var beforeSubmitCalls = 0
        val outcome = dialectSu.runChecked("echo 4 > /sys/class/backlight/bl/bl_power") {
            beforeSubmitCalls++
            true
        }
        assertEquals(1, beforeSubmitCalls)
        assertEquals(4, blPower)
        assertEquals("launched dialect-0 cmd followed by dialect-1 ENOENT must stay RAN_FAILED", RootRunOutcome.RAN_FAILED, outcome)

        // Part 2: Rootless panel (every su launch throws ENOENT) never marks cmd submitted, clears marker on
        // first NO_LAUNCH, and skips beforeSubmit + exec altogether on later sleeps once execFailureCache latches.
        val rootlessLaunches = AtomicInteger()
        val rootlessSu = SuShell(
            launch = {
                rootlessLaunches.incrementAndGet()
                throw IOException("Cannot run program \"su\": error=2, No such file or directory")
            },
            nowMs = { 0L },
            sleepMs = {},
        )
        var markerSaves = 0
        val saved = object : DisplacedScreenTimeout {
            override var displacedMs = -1
            override var displacedStayOnMask = -1
            override var displacedOnLevel = -1
            override var displacedBlPowerOff = false
            override fun recordDisplacedOnLevel(level: Int): Boolean { displacedOnLevel = level; return true }
            override fun recordDisplacedBlPowerOff(off: Boolean): Boolean {
                if (off) markerSaves++
                displacedBlPowerOff = off
                return true
            }
        }
        val backlight = FakeBacklight(level = 150)
        val tap = FakeWakeTap()
        val sc = ScreenController(
            backlight, FakeScreenPower(), rootlessSu,
            FakeDaemon(available = false), tap, ScreenOff.SU_BLPOWER, displacedTimeout = saved,
        )
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals(1, markerSaves)
        assertFalse("probe-only ENOENT without submitting cmd must clear marker", saved.displacedBlPowerOff)
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
        assertFalse(tap.armed)

        val launchesAfterFirst = rootlessLaunches.get()
        assertEquals(SleepOutcome.APPLIED, sc.sleep())
        assertEquals("latched rootKnownUnusable must skip marker write on subsequent sleeps", 1, markerSaves)
        assertEquals("latched rootKnownUnusable must skip su exec on subsequent sleeps", launchesAfterFirst, rootlessLaunches.get())
        assertFalse(saved.displacedBlPowerOff)
        assertEquals(WakeOutcome.WOKEN, sc.ensureOn())
    }

    private fun exitedProcess(rc: Int): Process = object : Process() {
        override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = InputStream.nullInputStream()
        override fun waitFor(): Int = rc
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
        override fun exitValue(): Int = rc
        override fun isAlive(): Boolean = false
        override fun destroy() = Unit
    }

    @Test fun helperlessDegradedWakeRefusesUnreadableBrightnessAndKeepsTouchArmedUntilLit() {
        for (route in listOf(ScreenOff.DAEMON_BLPOWER, ScreenOff.SU_BLPOWER)) {
            var writesWork = true
            var readable = true
            var physicalLevel = 150
            val localBacklight = object : Backlight {
                override fun getBrightness(): Int = if (readable) physicalLevel else -1
                override fun getCommanded(): Int = if (readable) physicalLevel else -1
                override fun setBrightness(level: Int) {
                    if (writesWork) physicalLevel = level.coerceIn(1, 255)
                }
                override fun setBrightnessRaw(level: Int) {
                    if (writesWork) physicalLevel = level.coerceIn(0, 255)
                }
            }
            val localTap = FakeWakeTap()
            var tapWakes = 0
            val sc = ScreenController(
                localBacklight, FakeScreenPower(), FakeRootShell(available = false, runResult = false),
                FakeDaemon(available = false), localTap, route,
            ).apply { onWakeByTap = { tapWakes++ } }

            BuiltinDashboard.onScreenAwake(true)
            try {
                assertEquals(SleepOutcome.APPLIED, sc.sleep())
                assertEquals(0, physicalLevel)
                assertTrue(localTap.armed)
                assertFalse(BuiltinDashboard.screenAwakeNow)

                // Rejected brightness restore + unreadable brightness readback: panel is still dark,
                // so neither HA ON nor a tap may clear intendedOff or disarm the touch window.
                writesWork = false
                readable = false
                assertEquals("$route: unreadable wake must fail", WakeOutcome.ACTUATION_FAILED, sc.ensureOn())
                assertTrue("$route: intendedOff stays set", sc.isIntendedOff())
                assertTrue("$route: touch wake stays armed after failed ON", localTap.armed)
                assertFalse("$route: dashboard stays frozen", BuiltinDashboard.screenAwakeNow)

                localTap.fireTap()
                assertEquals("$route: failed tap must not invoke callback", 0, tapWakes)
                assertTrue("$route: intendedOff stays set after failed tap", sc.isIntendedOff())
                assertTrue("$route: touch wake stays armed after failed tap", localTap.armed)
                assertFalse("$route: dashboard stays frozen after failed tap", BuiltinDashboard.screenAwakeNow)

                // Once brightness writes and positive readback recover, the next tap wakes cleanly.
                writesWork = true
                readable = true
                localTap.fireTap()
                assertEquals("$route: recovered tap wakes once", 1, tapWakes)
                assertEquals(150, physicalLevel)
                assertFalse(sc.isIntendedOff())
                assertFalse(localTap.armed)
                assertTrue(BuiltinDashboard.screenAwakeNow)
            } finally {
                BuiltinDashboard.onScreenAwake(true)
            }
        }
    }
}
