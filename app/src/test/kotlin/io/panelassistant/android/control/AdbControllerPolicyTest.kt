package io.panelassistant.android.control

import io.panelassistant.android.Config
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.platform.Daemon
import io.panelassistant.android.platform.HelperAdbState
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.testsupport.scratchDirectory

import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbControllerPolicyTest {
    private val emptyTcp = "  sl  local_address rem_address   st tx_queue rx_queue\n"

    @Test fun `direct positive properties win without a helper cross check`() {
        for ((name, value) in listOf(
            SERVICE_ADB_TCP_PORT_PROPERTY to "5555",
            PERSIST_ADB_TCP_PORT_PROPERTY to "43210",
            SERVICE_ADB_TLS_PORT_PROPERTY to "37123",
            PERSIST_ADB_TLS_SERVER_ENABLE_PROPERTY to "1",
            SERVICE_ADB_LISTEN_ADDRS_PROPERTY to "unfamiliar-socket-spec",
        )) {
            assertEquals(true, networkAdbActiveState(
                directRead = { if (it == name) value else null },
                helperRead = { error("direct positive must win") },
            ))
        }
    }

    @Test fun `hidden empty malformed and overflow direct properties use aggregate helper truth`() {
        for (value in listOf("", "65536", "not-a-port", "999999999999999999999999")) {
            assertNull(networkAdbActiveState({ if (it == SERVICE_ADB_TCP_PORT_PROPERTY) value else null }))
            assertEquals(false, networkAdbActiveState({ null }) { false })
            assertEquals(true, networkAdbActiveState({ null }) { true })
        }
    }

    @Test fun `classic adb listener is detected in IPv4 or IPv6 kernel inventory`() {
        val listen = emptyTcp + "   0: 00000000:15B3 00000000:0000 0A 00000000:00000000\n"
        assertEquals(true, parseTcpListenerInventory(listen))
        assertEquals(
            true,
            networkAdbListenerActiveState(
                directRead = { path -> if (path == "/proc/net/tcp6") listen else emptyTcp },
                helperRead = { null },
            ),
        )
        val nearby = emptyTcp + "   0: 00000000:15B4 00000000:0000 0A 00000000:00000000\n"
        assertEquals(false, parseTcpListenerInventory(nearby))
    }

    @Test fun `reassert follows the live listener, not ha-paneld's own persisted property`() {
        // Vendor init (service.adb.tcp.port=0 at boot) or an adbd restart leaves persist.adb.tcp.port=5555
        // set while nothing listens; that is exactly when the persisted intent must bring TCP back.
        val noListener = networkAdbListenerActiveState(directRead = { emptyTcp }, helperRead = { null })
        assertTrue(shouldReassertNetworkAdb(persisted = true, disablePending = false, rootAvailable = true, listening = noListener))
        // Already listening: restarting adbd would only drop live sessions.
        assertFalse(shouldReassertNetworkAdb(persisted = true, disablePending = false, rootAvailable = true, listening = true))
        // Unreadable listener: never restart adbd on a guess.
        assertFalse(shouldReassertNetworkAdb(persisted = true, disablePending = false, rootAvailable = true, listening = null))
        assertFalse(shouldReassertNetworkAdb(persisted = false, disablePending = false, rootAvailable = true, listening = false))
        assertFalse(shouldReassertNetworkAdb(persisted = true, disablePending = false, rootAvailable = false, listening = false))
    }

    @Test fun `diagnostics report whether a persisted network adb really listens`() {
        assertEquals("persistent (5555) · listening", networkAdbDiagnostic(persisted = true, active = true))
        assertTrue(networkAdbDiagnostic(persisted = true, active = false).startsWith("persistent (5555) · NOT listening"))
        assertEquals("persistent (5555) · listener unreadable", networkAdbDiagnostic(persisted = true, active = null))
        assertEquals("active (5555) · external — not persisted by Panel Assistant", networkAdbDiagnostic(persisted = false, active = true))
        assertEquals("off", networkAdbDiagnostic(persisted = false, active = false))
        assertEquals("unknown", networkAdbDiagnostic(persisted = false, active = null))
    }

    @Test fun `diagnostics say what keeps ADB off and that the owner's switch opens it`() {
        // The saved intent and Android's USB debugging setting say nothing about adbd while the lease holds.
        assertEquals("off (Keep ADB off; the Network ADB switch opens it)", networkAdbDiagnostic(persisted = true, active = false, managed = true))
        assertEquals("off (Keep ADB off; the Network ADB switch opens it)", networkAdbDiagnostic(persisted = false, active = null, managed = true))
        assertEquals("off (Hardened mode)", networkAdbDiagnostic(persisted = false, active = false, managed = true, hardened = true))
        assertEquals("off", networkAdbDiagnostic(persisted = false, active = false, managed = false, hardened = true))
        assertEquals("on in Android settings; ADB is stopped (Keep ADB off)", usbDebuggingDiagnostic("on", managed = true))
        assertEquals("on", usbDebuggingDiagnostic("on", managed = false))
    }

    @Test fun `listener proof fails closed on unreadable truncated or malformed inventory`() {
        assertNull(parseTcpListenerInventory(null))
        assertNull(parseTcpListenerInventory(""))
        assertNull(parseTcpListenerInventory(emptyTcp + "broken\n"))
        assertNull(networkAdbListenerActiveState(directRead = { null }, helperRead = { null }))
    }

    @Test fun `remote adb is inactive only when properties and both listener inventories are inactive`() {
        assertEquals(false, remoteAdbActiveState(propertyState = false, listenerState = false))
        assertEquals(true, remoteAdbActiveState(propertyState = false, listenerState = true))
        assertNull(remoteAdbActiveState(propertyState = false, listenerState = null))
        assertNull(remoteAdbActiveState(propertyState = null, listenerState = false))
    }

    @Test fun `settled inactive proof rejects delayed listener republish`() {
        var now = 0L
        var samples = 0
        val settled = proveSettledNetworkAdbInactive(
            sample = {
                samples++
                if (now >= 2_000L) true else false
            },
            monotonicMs = { now },
            waitMs = { delay -> now += delay; true },
        )

        assertFalse(settled)
        assertTrue(samples >= 2)
    }

    @Test fun `settled inactive proof requires repeated complete samples across stabilization`() {
        var now = 0L
        var samples = 0
        assertTrue(proveSettledNetworkAdbInactive(
            sample = { samples++; false },
            monotonicMs = { now },
            waitMs = { delay -> now += delay; true },
        ))
        assertEquals(5, samples)
        assertEquals(3_000L, now)
    }

    @Test fun `settled inactive proof fails on unknown sample and interrupted wait`() {
        var now = 0L
        assertFalse(proveSettledNetworkAdbInactive(
            sample = { null },
            monotonicMs = { now },
            waitMs = { delay -> now += delay; true },
        ))
        now = 0L
        assertFalse(proveSettledNetworkAdbInactive(
            sample = { false },
            monotonicMs = { now },
            waitMs = { false },
        ))
    }

    @Test fun `unknown property state fails closed`() {
        assertNull(networkAdbActiveState(directRead = { "" }, helperRead = { null }))
        assertNull(
            networkAdbActiveState(
                directRead = { property ->
                    when (property) {
                        SERVICE_ADB_TCP_PORT_PROPERTY -> "-1"
                        SERVICE_ADB_TLS_PORT_PROPERTY -> "not-a-port"
                        PERSIST_ADB_TLS_SERVER_ENABLE_PROPERTY -> "0"
                        else -> null
                    }
                },
                helperRead = { null },
            ),
        )
    }

    @Test fun `network adb transitions stop at the first failed privileged step`() {
        assertEquals(
            "setprop persist.adb.tcp.port 5555 && " +
                "setprop service.adb.tcp.port 5555 && " +
                "setprop ctl.restart adbd",
            networkAdbEnableCommand(),
        )
        assertEquals(
            "setprop service.adb.listen_addrs \"\" && " +
                "setprop persist.adb.tcp.port \"\" && " +
                "setprop service.adb.tcp.port \"\" && " +
                "setprop persist.adb.tls_server.enable 0 && " +
                "setprop service.adb.tls.port \"\" && " +
                "setprop ctl.restart adbd",
            networkAdbDisableCommand(),
        )
        assertFalse(networkAdbEnableCommand().contains(';'))
        assertFalse(networkAdbDisableCommand().contains(';'))
    }

    @Test fun `disable transition publishes marker before teardown and clears it last`() {
        val model = DisableTransitionModel()

        assertTrue(model.run())

        assertEquals(
            listOf("arm", "clear-properties", "restart-adbd", "settled-samples", "ownership-false", "clear-marker"),
            model.events,
        )
        assertFalse(model.owned)
        assertFalse(model.marker)
    }

    @Test fun `shared security transition gate permits ordered reentrant compositions`() {
        var entered = 0
        assertTrue(RemoteDebugSecurityTransitionGate.withLock {
            entered++
            RemoteDebugSecurityTransitionGate.withLock {
                entered++
                true
            }
        })
        assertEquals(2, entered)
    }

    @Test fun `security mutations advance epoch and only exact current replay can commit`() {
        val before = RemoteDebugSecurityTransitionGate.authorityEpoch()
        assertEquals(
            RemoteDebugAuthorityResult.Value("before"),
            RemoteDebugSecurityTransitionGate.withEpoch(before) { "before" },
        )

        RemoteDebugSecurityTransitionGate.mutate { Unit }
        val after = RemoteDebugSecurityTransitionGate.authorityEpoch()
        assertFalse(before == after)
        assertEquals(
            RemoteDebugAuthorityResult.Changed,
            RemoteDebugSecurityTransitionGate.withEpoch(before) { "stale" },
        )
        assertEquals(
            RemoteDebugAuthorityResult.Value("current"),
            RemoteDebugSecurityTransitionGate.withEpoch(after) { "current" },
        )
    }

    @Test fun `every process cut resumes disable without re-enabling TCP`() {
        ProcessCut.values().forEach { cut ->
            val model = DisableTransitionModel()

            assertFalse("first attempt must stop at $cut", model.run(cut))
            assertFalse(
                "startup must never re-enable at $cut",
                shouldReassertNetworkAdb(
                    persisted = model.owned,
                    disablePending = model.marker,
                    rootAvailable = true,
                    listening = false,
                ),
            )
            assertTrue("startup recovery must settle $cut", model.run())
            assertFalse(model.owned)
            assertFalse(model.marker)
            assertFalse(model.propertiesActive)
            assertFalse(model.listenerActive)
        }
    }

    @Test fun `corrupt marker remains a fail closed disable instruction`() {
        val directory = scratchDirectory("network-adb-disable-marker").toFile()
        try {
            val file = directory.resolve("network-adb-disable.v1")
            val marker = NetworkAdbDisableTransitionMarker(file)

            assertFalse(marker.isPending())
            assertTrue("fresh marker publication must complete before teardown", marker.arm())
            assertTrue(marker.isPending())
            assertTrue(marker.clear())

            file.writeText("unexpected marker contents")
            assertTrue(marker.isPending())
            assertTrue(marker.arm())
            assertFalse(shouldReassertNetworkAdb(true, marker.isPending(), true, false))
            assertTrue(marker.clear())
            assertFalse(marker.isPending())

            assertTrue(file.mkdir())
            assertTrue(marker.isPending())
            assertTrue("a corrupt entry still permits OFF recovery", marker.arm())
            assertFalse(shouldReassertNetworkAdb(true, marker.isPending(), true, false))
            assertTrue("an empty corrupt entry is removable only by final cleanup", marker.clear())
            assertFalse(marker.isPending())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `ownership commit failure retains marker after settled listener proof`() {
        var marker = false
        var owned = true

        assertFalse(completeNetworkAdbDisableTransition(
            owned = { owned },
            disablePending = { marker },
            armDisable = { marker = true; true },
            teardown = { true },
            inactiveReadback = { true },
            clearOwnership = { false },
            clearDisable = { marker = false; true },
        ))

        assertTrue(owned)
        assertTrue(marker)
    }

    @Test fun `OFF without root clears the intent and keeps a teardown owed until root returns`() {
        // Enabled with root, root lost, OFF requested with no marker pending: the listener may be the
        // app's own, so OFF must not forget it.
        var owned = true
        var marker = false
        var root = false
        var listening = true
        val teardowns = mutableListOf<Boolean>()
        fun off() = completeNetworkAdbDisableTransition(
            owned = { owned },
            rootAvailable = { root },
            disablePending = { marker },
            armDisable = { marker = true; true },
            teardown = { teardowns += root; if (root) listening = false; root },
            inactiveReadback = { !listening },
            clearOwnership = { owned = false; true },
            clearDisable = { marker = false; true },
        )

        assertTrue(off())
        assertFalse(owned)
        assertTrue(marker)
        assertTrue(teardowns.isEmpty())

        // Root comes back: the reassert's transition sees the marker and closes the port.
        root = true
        assertTrue(off())
        assertEquals(listOf(true), teardowns)
        assertFalse(listening)
        assertFalse(marker)
    }

    @Test fun `OFF without root on a closed port clears intent and any old marker`() {
        var owned = true
        var marker = true
        assertTrue(completeNetworkAdbDisableTransition(
            owned = { owned },
            rootAvailable = { false },
            disablePending = { marker },
            armDisable = { marker = true; true },
            teardown = { error("no teardown without root") },
            inactiveReadback = { true },
            clearOwnership = { owned = false; true },
            clearDisable = { marker = false; true },
        ))
        assertFalse(owned)
        assertFalse(marker)
    }

    @Test fun `Hardened commits only after settled disable ownership and marker cleanup`() {
        val events = mutableListOf<String>()
        var owned = true
        var marker = true

        val result = completeHardenedNetworkAdbAdmission(
            disableRequired = true,
            finishDisable = {
                events += "settled-samples"
                owned = false
                events += "ownership-false"
                marker = false
                events += "clear-marker"
                true
            },
            proveInactive = { error("completed disable already supplied the settled proof") },
            activeReadback = { error("completed disable needs no diagnostic sample") },
            ownershipEnabled = { owned },
            disableAbsentDurably = { !marker },
            commitHardened = { events += "commit-hardened"; true },
        )

        assertEquals(HardenedNetworkAdbAdmission.APPLIED, result)
        assertEquals(
            listOf("settled-samples", "ownership-false", "clear-marker", "commit-hardened"),
            events,
        )
    }

    @Test fun `Hardened admission accommodates measured inactive observation cost`() {
        val directory = scratchDirectory("network-adb-measured-proof").toFile()
        try {
            val marker = NetworkAdbDisableTransitionMarker(directory.resolve("network-adb-disable.v1"))
            var owned = true
            var committed = false
            var now = 0L
            var samples = 0
            // Four captured Electron observations; the fifth repeats the slowest observation.
            val costs = longArrayOf(1_036L, 920L, 919L, 1_013L, 1_036L)
            val result = completeHardenedNetworkAdbAdmission(
                disableRequired = true,
                finishDisable = {
                    completeNetworkAdbDisableTransition(
                        owned = { owned },
                        disablePending = marker::isPending,
                        armDisable = marker::arm,
                        teardown = { assertTrue(marker.isPending()); true },
                        inactiveReadback = {
                            proveSettledNetworkAdbInactive(
                                sample = { now += costs.getOrElse(samples++) { 1_036L }; false },
                                monotonicMs = { now },
                                waitMs = { delay -> now += delay; true },
                            )
                        },
                        clearOwnership = { owned = false; true },
                        clearDisable = marker::clear,
                    )
                },
                proveInactive = { error("disable supplies the settled proof") },
                activeReadback = { error("completed disable needs no diagnostic sample") },
                ownershipEnabled = { owned },
                disableAbsentDurably = marker::isAbsentDurably,
                commitHardened = {
                    assertFalse(owned)
                    assertTrue(marker.isAbsentDurably())
                    committed = true
                    true
                },
            )
            assertEquals(HardenedNetworkAdbAdmission.APPLIED, result)
            assertEquals(5, samples)
            assertFalse(owned)
            assertTrue(marker.isAbsentDurably())
            assertTrue(committed)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `slow inactive observations still retain pending recovery on deadline expiry`() {
        val directory = scratchDirectory("network-adb-expired-proof").toFile()
        try {
            val marker = NetworkAdbDisableTransitionMarker(directory.resolve("network-adb-disable.v1"))
            var owned = true
            var now = 0L
            assertEquals(HardenedNetworkAdbAdmission.DISABLE_FAILED, completeHardenedNetworkAdbAdmission(
                disableRequired = true,
                finishDisable = {
                    completeNetworkAdbDisableTransition(
                        owned = { owned },
                        disablePending = marker::isPending,
                        armDisable = marker::arm,
                        teardown = { true },
                        inactiveReadback = {
                            proveSettledNetworkAdbInactive(
                                sample = { now += 2_000L; false },
                                monotonicMs = { now },
                                waitMs = { delay -> now += delay; true },
                            )
                        },
                        clearOwnership = { owned = false; true },
                        clearDisable = marker::clear,
                    )
                },
                proveInactive = { error("owned disable must supply proof") },
                activeReadback = { error("owned failure retains recovery") },
                ownershipEnabled = { owned },
                disableAbsentDurably = marker::isAbsentDurably,
                commitHardened = { error("expired proof must not change mode") },
            ))
            assertTrue(owned)
            assertTrue(marker.isPending())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun `Hardened commit cut leaves safe state and retries from fresh inactive proof`() {
        var owned = false
        var marker = false
        var commits = 0

        assertEquals(
            HardenedNetworkAdbAdmission.COMMIT_FAILED,
            completeHardenedNetworkAdbAdmission(
                disableRequired = true,
                finishDisable = { true },
                proveInactive = { error("disable supplied proof") },
                activeReadback = { null },
                ownershipEnabled = { owned },
                disableAbsentDurably = { !marker },
                commitHardened = { commits++; false },
            ),
        )
        assertFalse(owned)
        assertFalse(marker)
        assertEquals(
            HardenedNetworkAdbAdmission.APPLIED,
            completeHardenedNetworkAdbAdmission(
                disableRequired = false,
                finishDisable = { error("there is no pending disable") },
                proveInactive = { true },
                activeReadback = { null },
                ownershipEnabled = { owned },
                disableAbsentDurably = { !marker },
                commitHardened = { commits++; true },
            ),
        )
        assertEquals(2, commits)
    }

    @Test fun `one shot false sample cannot admit Hardened after unsettled proof`() {
        var committed = false
        assertEquals(
            HardenedNetworkAdbAdmission.UNVERIFIED,
            completeHardenedNetworkAdbAdmission(
                disableRequired = false,
                finishDisable = { error("there is no pending disable") },
                proveInactive = { false },
                activeReadback = { false },
                ownershipEnabled = { false },
                disableAbsentDurably = { true },
                commitHardened = { committed = true; true },
            ),
        )
        assertFalse(committed)
    }

    private enum class ProcessCut {
        BEFORE_PROPERTY_CLEARS,
        AFTER_PROPERTY_CLEARS,
        AFTER_ADBD_RESTART,
        AFTER_SETTLED_SAMPLES,
        AFTER_OWNERSHIP_COMMIT,
        AFTER_MARKER_REMOVAL,
    }

    private class DisableTransitionModel {
        var owned = true
        var marker = false
        var propertiesActive = true
        var listenerActive = true
        val events = mutableListOf<String>()

        fun run(cut: ProcessCut? = null): Boolean = completeNetworkAdbDisableTransition(
            owned = { owned },
            disablePending = { marker },
            armDisable = {
                marker = true
                events += "arm"
                true
            },
            teardown = teardown@{
                if (cut == ProcessCut.BEFORE_PROPERTY_CLEARS) return@teardown false
                propertiesActive = false
                events += "clear-properties"
                if (cut == ProcessCut.AFTER_PROPERTY_CLEARS) return@teardown false
                listenerActive = false
                events += "restart-adbd"
                cut != ProcessCut.AFTER_ADBD_RESTART
            },
            inactiveReadback = {
                events += "settled-samples"
                !propertiesActive && !listenerActive && cut != ProcessCut.AFTER_SETTLED_SAMPLES
            },
            clearOwnership = {
                owned = false
                events += "ownership-false"
                cut != ProcessCut.AFTER_OWNERSHIP_COMMIT
            },
            clearDisable = {
                marker = false
                events += "clear-marker"
                cut != ProcessCut.AFTER_MARKER_REMOVAL
            },
        )
    }

    /** A root boundary that records, for each availability check, whether another thread could take the gate,
     *  and runs [duringCheck] inside the check (with the gate free on the plain path) to stage a race. */
    private class GateObservingRoot(
        private val inner: FakeRootShell,
        private val duringCheck: (Int) -> Unit = {},
    ) : RootShell by inner {
        val checksWithGateFree = mutableListOf<Boolean>()
        override fun available(): Boolean {
            checksWithGateFree += transitionGateFreeForAnotherThread()
            duringCheck(checksWithGateFree.size)
            return inner.available()
        }
    }

    private class ReassertRig(name: String) {
        val config = Config(fakePreferences().instance)
        val marker = NetworkAdbDisableTransitionMarker(scratchDirectory(name).resolve("disable").toFile())
        val inner = FakeRootShell()

        /** Runs reassert and returns how far the transition epoch moved. */
        fun reassert(root: RootShell, helperOwnsAdb: () -> Boolean = ManagedNetworkAdb::ownsRuntime): Long {
            val before = RemoteDebugSecurityTransitionGate.authorityEpoch()
            gateObservingController(root, config, marker, helperOwnsAdb).reassert()
            return RemoteDebugSecurityTransitionGate.authorityEpoch() - before
        }
    }

    @Test fun `reassert reads root availability once, with the gate free, before re-opening a persisted port`() {
        val rig = ReassertRig("adb-reassert-on")
        assertTrue(rig.config.setNetworkAdbEnabled(true))
        val root = GateObservingRoot(rig.inner)

        assertEquals(1L, rig.reassert(root))

        assertEquals(listOf(true), root.checksWithGateFree)
        assertEquals(listOf(networkAdbEnableCommand()), rig.inner.ran)
    }

    @Test fun `reassert still reads root, with the gate free, when nothing is persisted`() {
        val rig = ReassertRig("adb-reassert-none")
        val root = GateObservingRoot(rig.inner)

        assertEquals(1L, rig.reassert(root))

        assertEquals(listOf(true), root.checksWithGateFree)
        assertEquals(emptyList<String>(), rig.inner.ran)
    }

    @Test fun `interrupted OFF recovery checks root inside the gate`() {
        val rig = ReassertRig("adb-reassert-off")
        assertTrue(rig.config.setNetworkAdbEnabled(true))
        assertTrue(rig.marker.arm())
        val root = GateObservingRoot(rig.inner)

        assertEquals(1L, rig.reassert(root))

        // Unchanged recovery: the check before the transition and the one the transition repeats are both
        // made inside the gate.
        assertEquals(listOf(false, false), root.checksWithGateFree)
        assertEquals(listOf(networkAdbDisableCommand()), rig.inner.ran)
        assertFalse(rig.marker.isPending())
        assertFalse(rig.config.networkAdbEnabled)
    }

    @Test fun `an OFF armed during the gate-free read is recovered under the gate, never re-opened`() {
        val rig = ReassertRig("adb-reassert-race-off")
        assertTrue(rig.config.setNetworkAdbEnabled(true))
        val root = GateObservingRoot(rig.inner) { if (it == 1) assertTrue(rig.marker.arm()) }

        assertEquals(1L, rig.reassert(root))

        assertEquals(listOf(true, false, false), root.checksWithGateFree)
        assertEquals(listOf(networkAdbDisableCommand()), rig.inner.ran)
        assertFalse(rig.marker.isPending())
    }

    @Test fun `intent cleared during the gate-free read leaves the port closed`() {
        val rig = ReassertRig("adb-reassert-race-intent")
        assertTrue(rig.config.setNetworkAdbEnabled(true))
        val root = GateObservingRoot(rig.inner) { assertTrue(rig.config.setNetworkAdbEnabled(false)) }

        assertEquals(1L, rig.reassert(root))

        assertEquals(listOf(true), root.checksWithGateFree)
        assertEquals(emptyList<String>(), rig.inner.ran)
    }

    @Test fun `helper taking network adb during the gate-free read stops the re-assert`() {
        val saved = ManagedNetworkAdb.managed
        try {
            val rig = ReassertRig("adb-reassert-race-managed")
            assertTrue(rig.config.setNetworkAdbEnabled(true))
            val root = GateObservingRoot(rig.inner) { ManagedNetworkAdb.managed = true }

            assertEquals(1L, rig.reassert(root))

            assertEquals(listOf(true), root.checksWithGateFree)
            assertEquals(emptyList<String>(), rig.inner.ran)
        } finally {
            ManagedNetworkAdb.managed = saved
        }
    }

    @Test fun `helper giving network adb back while reassert takes the gate re-asserts after a gate-free root read`() {
        val rig = ReassertRig("adb-reassert-race-release")
        assertTrue(rig.config.setNetworkAdbEnabled(true))
        // Owned when first sampled, given back by the time the transition is published and every read after.
        val ownership = ArrayDeque(listOf(true))
        val root = GateObservingRoot(rig.inner)

        val epochSteps = rig.reassert(root) { ownership.removeFirstOrNull() ?: false }

        assertEquals(listOf(true), root.checksWithGateFree)
        assertEquals(listOf(networkAdbEnableCommand()), rig.inner.ran)
        // The re-decision after the gate-free read is a second transition, only in this race.
        assertEquals(2L, epochSteps)
    }

    @Test fun `reassert does not check root while the helper owns network adb`() {
        val saved = ManagedNetworkAdb.managed
        try {
            ManagedNetworkAdb.managed = true
            val rig = ReassertRig("adb-reassert-managed")
            assertTrue(rig.config.setNetworkAdbEnabled(true))

            assertEquals(1L, rig.reassert(rig.inner))

            assertEquals(0, rig.inner.availabilityChecks)
            assertEquals(emptyList<String>(), rig.inner.ran)
        } finally {
            ManagedNetworkAdb.managed = saved
        }
    }
}

private fun gateObservingController(
    root: RootShell,
    config: Config,
    marker: NetworkAdbDisableTransitionMarker,
    helperOwnsAdb: () -> Boolean = ManagedNetworkAdb::ownsRuntime,
): AdbController {
    var elapsed = 0L
    return AdbController(
        config, marker, root,
        daemon = object : Daemon by FakeDaemon() {
            override fun adbState() = HelperAdbState(false, false)
        },
        directPropertyRead = { null },
        directListenerRead = { null },
        monotonicMs = { elapsed },
        waitMs = { elapsed += it; true },
        helperOwnsAdb = helperOwnsAdb,
    )
}
