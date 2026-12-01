package io.panelassistant.android.util

import io.panelassistant.android.Config
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.FakeDaemon
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.NetworkAdbDisableTransitionMarker
import io.panelassistant.android.control.RemoteDebugSecurityTransitionGate
import io.panelassistant.android.control.networkAdbDisableCommand
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.platform.HelperAdbState
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.BundledHelperShellFixtures.incumbentBuild
import io.panelassistant.android.util.BundledHelperShellFixtures.stagedBuild
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A 1.1 app meets a released v1.0.x helper, which answers the capability query with `ERR ARGS retire` and
 * knows only its original APP request. Its drain opens network ADB unless adbd already serves 5555, so the
 * installer sends that request only over a listener it has proved, and every outcome leaves ADB and the
 * owner's switch as they were. Driven through installBundledHelperReplacement and the production guarded
 * authority, with the panel's ADB, the helper socket and the released incumbent faked at their boundaries.
 */
class BundledHelperReleasedIncumbentTest {
    private val sha = "5".repeat(64)
    private val nonce = "6".repeat(64)

    /** LOST_REPLY_LATE_DISPATCH: the reply is lost and the request waits on its own socket while the incumbent
     *  keeps answering probes, then is dispatched and installs. */
    private enum class Outcome { INSTALLED, ROLLED_BACK, NOT_ACKNOWLEDGED, LOST_REPLY_LATE_DISPATCH }

    private inner class Panel(
        listening: Boolean,
        ownerOn: Boolean = false,
        ownerOff: Boolean = false,
        private val minor: Int = 17,
        private val capability: String = "ERR ARGS retire",
        private val outcome: Outcome = Outcome.INSTALLED,
        /** Where adbd binds 5555; the released drain counts only the every-address row as open. */
        private val boundTo: String = "00000000000000000000000000000000",
        /** init.svc.adbd, which the released drain also requires to be running. */
        adbd: String = "running",
        /** The released drain stops at an unreadable /proc/net/tcp before it looks at tcp6. */
        private val tcpReadable: Boolean = true,
        private val onStage: Panel.() -> Unit = {},
        private val duringSend: Panel.() -> Unit = {},
    ) {
        var listening = listening
            private set
        var adbdRestarts = 0
            private set
        val sent = mutableListOf<String>()
        var staged = 0
            private set
        private var serving = incumbentBuild
        private val preferences = fakePreferences()
        val config = Config(preferences.instance).also {
            if (ownerOn) assertTrue(it.setNetworkAdbEnabled(true))
            if (ownerOff) assertTrue(it.setNetworkAdbExplicitOff(true))
        }
        val marker = NetworkAdbDisableTransitionMarker(
            scratchDirectory("released-incumbent-adb").resolve("adb-off").toFile(),
        )
        val root = FakeRootShell(
            outputs = mapOf("getprop init.svc.adbd" to "$adbd\n"),
            onRun = { if (it == networkAdbDisableCommand()) this@Panel.listening = false },
        )
        private var clock = 0L

        /** The owner's Network ADB OFF, through the controller's own switch path. */
        fun pressOff() = controller().set(false, recordOwnerOff = true)

        /** The released drain (v1.0.5 adb_recovery.c set_network(1)): a no-op over a live 5555 listener. */
        private fun releasedDrain() {
            if (!listening) { listening = true; adbdRestarts++ }
        }

        private val transport = object : GuardDbMaintenanceTransport {
            override fun send(command: String): String? {
                sent += command
                return if (command == GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST) capability else null
            }

            override fun sendLong(command: String, timeoutMs: Long): DaemonLongResult {
                sent += command
                if (!command.startsWith("GUARDRETIRE APP ")) return DaemonLongResult.Reply("ERR ARGS retire")
                duringSend()
                // The worker replies and exits; its supervisor drains before either build serves again.
                drainPending = true
                return if (outcome == Outcome.NOT_ACKNOWLEDGED || outcome == Outcome.LOST_REPLY_LATE_DISPATCH) {
                    DaemonLongResult.Indeterminate
                } else DaemonLongResult.Reply("OK GUARDRETIRE 1 REQUESTED")
            }

            override fun sendFile(command: String, file: java.io.File, timeoutMs: Long): DaemonStreamResult =
                error("a retirement streams no file")

            override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = null
        }

        fun controller() = AdbController(
            Config(preferences.instance),
            marker,
            root,
            daemon = object : Daemon by FakeDaemon() {
                override fun adbState() = HelperAdbState(listening, listening)
            },
            directPropertyRead = { null },
            directListenerRead = { path -> inventory(path) },
            replacementProbe = { probe() },
            monotonicMs = { clock },
            waitMs = { clock += it; true },
        )

        private fun inventory(path: String): String? {
            val header = "  sl  local_address                         rem_address                           st\n"
            return when {
                path == "/proc/net/tcp" && !tcpReadable -> null
                path == "/proc/net/tcp6" && listening ->
                    header + "   1: $boundTo:15B3 00000000000000000000000000000000:0000 0A\n"
                else -> header
            }
        }

        private var drainPending = false
        private var probesBeforeDispatch = if (outcome == Outcome.LOST_REPLY_LATE_DISPATCH) 2 else 0

        /** Whether the ADB transition lock was free while the released drain ran, probed from another thread. */
        var drainOutsideLock = false
            private set

        private fun transitionLockFree(): Boolean {
            val probe = Thread { RemoteDebugSecurityTransitionGate.withLock { } }.also { it.start() }
            probe.join(200)
            return !probe.isAlive
        }

        private fun probe(): HelperReplacementProbe.Settled {
            if (drainPending && probesBeforeDispatch > 0) {
                probesBeforeDispatch--
                return settled()
            }
            if (drainPending) {
                drainPending = false
                drainOutsideLock = transitionLockFree()
                releasedDrain()
                if (outcome == Outcome.INSTALLED || outcome == Outcome.LOST_REPLY_LATE_DISPATCH) serving = stagedBuild
            }
            return settled()
        }

        private fun settled() = HelperReplacementProbe.Settled(
            if (serving == stagedBuild) HelperReplacementBuild.NEW else HelperReplacementBuild.OLD,
        )

        fun install(): BundledHelperInstaller.Result {
            val adb = controller()
            return installBundledHelperReplacement(
                BundledHelperReplacementMode.GUARDED_RETIRE,
                stagedBuild, incumbentBuild,
                GuardDbMaintenanceProtocol.SelfIdentity(1, incumbentBuild, incumbentBuild),
                priorRecord = null,
                stage = { staged++; onStage(); true },
                guarded = { admission ->
                    retireBundledHelperIncumbent(
                        admission, GuardDbMaintenanceClient(transport), sha, stagedBuild, incumbentBuild,
                        probe = { probe() }, pause = {}, polls = 3, adb = adb, nonce = { nonce },
                    )
                },
                legacy = { error("a Guard incumbent never takes the pre-Guard takeover") },
                fresh = { error("the incumbent is serving") },
                cleanup = { true },
                guardedCapability = GuardDbMaintenanceClient(transport)::appRetireCapability,
                releasedLeavesAdbAsIs = {
                    releasedRetirementLeavesAdbAsIs(
                        HelperIdentityStatus.Compatible(HelperIdentity("1.$minor.0", 1, minor)),
                        adb::releasedRetirementLeavesAdbAsIs,
                    )
                },
            )
        }
    }

    private val releasedRequest = "GUARDRETIRE APP $nonce $sha $stagedBuild"

    @Test fun `an owner Network ADB that is open lets the released helper be replaced and stays exactly as it was`() {
        val panel = Panel(listening = true, ownerOn = true)
        assertEquals(BundledHelperInstaller.Result.INSTALLED, panel.install())
        assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST, releasedRequest), panel.sent)
        assertEquals(1, panel.staged)
        assertTrue(panel.listening)
        assertEquals(0, panel.adbdRestarts)
        assertTrue("the owner's switch still reads ON", panel.controller().isPersisted())
        assertFalse(panel.config.adbOpenedByHelper)
        assertNull(panel.config.networkAdbReplacement)
        assertTrue("no root ADB command", panel.root.ran.isEmpty())
        assertFalse("ADB transitions wait until the drain has run", panel.drainOutsideLock)
    }

    @Test fun `an open listener the owner never chose stays open and is never marked as the app listener`() {
        for (ownerOff in listOf(false, true)) {
            val panel = Panel(listening = true, ownerOff = ownerOff)
            assertEquals(BundledHelperInstaller.Result.INSTALLED, panel.install())
            assertEquals(releasedRequest, panel.sent.last())
            assertTrue(panel.listening)
            assertEquals(0, panel.adbdRestarts)
            assertFalse(panel.controller().isPersisted())
            assertFalse(panel.config.adbOpenedByHelper)
            assertNull(panel.config.networkAdbReplacement)
            assertTrue(panel.root.ran.isEmpty())
        }
    }

    @Test fun `closed ADB keeps the released helper serving with nothing staged or sent`() {
        for (ownerOff in listOf(false, true)) {
            val panel = Panel(listening = false, ownerOff = ownerOff)
            assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, panel.install())
            assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST), panel.sent)
            assertEquals(0, panel.staged)
            assertFalse(panel.listening)
            assertNull(panel.config.networkAdbReplacement)
        }
    }

    @Test fun `v1_0_0 and the intermediate replies and an address bound listener keep serving`() {
        for (panel in listOf(
            Panel(listening = true, ownerOn = true, boundTo = "0000000000000000FFFF00000A0C1FAC"),
            Panel(listening = true, ownerOn = true, minor = 15),
            Panel(listening = true, ownerOn = true, minor = 16),
            Panel(listening = true, ownerOn = true, capability = "OK GUARDRETIRE 1 APP_SAFE"),
            Panel(listening = true, ownerOn = true, capability = "OK GUARDRETIRE 2 APP_PRESERVE"),
        )) {
            assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, panel.install())
            assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST), panel.sent)
            assertEquals(0, panel.staged)
        }
    }

    @Test fun `a held lease or a pending OFF keeps the released helper serving over an open listener`() {
        val pendingOff = Panel(listening = true)
        assertTrue(pendingOff.marker.arm())
        val held = Panel(listening = true, ownerOn = true)
        val previous = ManagedNetworkAdb.managed
        for ((panel, lease) in listOf(pendingOff to false, held to true)) {
            ManagedNetworkAdb.managed = lease
            try {
                assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, panel.install())
            } finally {
                ManagedNetworkAdb.managed = previous
            }
            assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST), panel.sent)
            assertEquals(0, panel.staged)
            assertTrue(panel.listening)
        }
    }

    @Test fun `adbd not running or an unreadable IPv4 table keeps the released helper serving`() {
        for (panel in listOf(
            Panel(listening = true, ownerOn = true, adbd = "stopped"),
            Panel(listening = true, ownerOn = true, tcpReadable = false),
        )) {
            assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, panel.install())
            assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST), panel.sent)
            assertEquals(0, panel.staged)
        }
    }

    @Test fun `an owner OFF while the helper is staged sends no released request`() {
        val panel = Panel(listening = true, ownerOn = true, onStage = { pressOff() })
        assertEquals(BundledHelperInstaller.Result.FAILED, panel.install())
        assertEquals(1, panel.staged)
        assertFalse(releasedRequest in panel.sent)
        assertFalse("the owner closed ADB and nothing reopened it", panel.listening)
        assertEquals(0, panel.adbdRestarts)
        assertNull(panel.config.networkAdbReplacement)
    }

    @Test fun `an owner OFF pressed while the released request is in flight waits for the drain then closes ADB`() {
        var off: Thread? = null
        val panel = Panel(listening = true, ownerOn = true, duringSend = {
            off = Thread { pressOff() }.also { it.start() }
            off!!.join(200)
            assertTrue("the OFF waits on the ADB transition lock", off!!.isAlive)
        })
        assertEquals(BundledHelperInstaller.Result.INSTALLED, panel.install())
        off!!.join(10_000)
        assertFalse(off!!.isAlive)
        assertEquals("the drain ran over the open listener", 0, panel.adbdRestarts)
        assertFalse("the owner OFF then closed ADB", panel.listening)
        assertFalse(panel.controller().isPersisted())
    }

    @Test fun `a lost reply dispatched late keeps an owner OFF waiting until the drain has run`() {
        var off: Thread? = null
        val panel = Panel(listening = true, ownerOn = true, outcome = Outcome.LOST_REPLY_LATE_DISPATCH, duringSend = {
            off = Thread { pressOff() }.also { it.start() }
            off!!.join(200)
            assertTrue("the OFF waits on the ADB transition lock", off!!.isAlive)
        })
        assertEquals(BundledHelperInstaller.Result.INSTALLED, panel.install())
        off!!.join(10_000)
        assertFalse(off!!.isAlive)
        assertEquals("the late drain ran over the open listener", 0, panel.adbdRestarts)
        assertFalse("the owner OFF then closed ADB", panel.listening)
    }

    @Test fun `a lost reply dispatched late drains while ADB transitions wait`() {
        val panel = Panel(listening = true, ownerOn = true, outcome = Outcome.LOST_REPLY_LATE_DISPATCH)
        assertEquals(BundledHelperInstaller.Result.INSTALLED, panel.install())
        assertFalse("an unacknowledged request holds the lock past the incumbent's answers", panel.drainOutsideLock)
        assertEquals(0, panel.adbdRestarts)
        assertTrue(panel.listening)
    }

    @Test fun `a saved owner OFF whose teardown never finished keeps the released helper serving`() {
        val panel = Panel(listening = true, ownerOn = true, ownerOff = true)
        assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, panel.install())
        assertEquals(listOf(GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST), panel.sent)
        assertEquals(0, panel.staged)
        assertTrue(panel.listening)
    }

    @Test fun `a released rollback leaves ADB open and a later start tries again`() {
        val panel = Panel(listening = true, ownerOn = true, outcome = Outcome.ROLLED_BACK)
        assertEquals(BundledHelperInstaller.Result.FAILED, panel.install())
        assertTrue(panel.listening)
        assertEquals(0, panel.adbdRestarts)
        assertNull("acknowledged rollback settles the owner's record", panel.config.networkAdbReplacement)
        assertTrue(panel.controller().isPersisted())
        assertEquals(BundledHelperInstaller.Result.FAILED, panel.install())
        assertEquals(2, panel.sent.count { it == releasedRequest })
    }

    @Test fun `a lost reply never moves ADB or the owner switch`() {
        val panel = Panel(listening = true, ownerOn = true, outcome = Outcome.NOT_ACKNOWLEDGED)
        assertEquals(BundledHelperInstaller.Result.FAILED, panel.install())
        assertTrue(panel.listening)
        assertEquals(0, panel.adbdRestarts)
        assertTrue(panel.controller().isPersisted())
        assertFalse(panel.config.adbOpenedByHelper)
        assertTrue(panel.root.ran.isEmpty())
    }
}
