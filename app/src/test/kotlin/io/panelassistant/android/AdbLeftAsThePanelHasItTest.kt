package io.panelassistant.android

import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.NetworkAdbDisableTransitionMarker
import io.panelassistant.android.panelassistant.LocalAdbEndpoint
import io.panelassistant.android.panelassistant.LocalAdbRuntime
import io.panelassistant.android.panelassistant.LocalAdbState
import io.panelassistant.android.panelassistant.PanelAssistantCommandResult
import io.panelassistant.android.panelassistant.RootLocalAdbEndpoint
import io.panelassistant.android.panelassistant.adoptPre104AdbHoldFromIncumbent
import io.panelassistant.android.panelassistant.refreshBundledHelperForKeepOff
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.testsupport.PanelRuntimeRig
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.BundledHelperInstaller
import io.panelassistant.android.util.BundledHelperReplacementMode
import io.panelassistant.android.util.CompanionHelperProtocol
import io.panelassistant.android.util.GuardDbMaintenanceClient
import io.panelassistant.android.util.GuardDbMaintenanceProtocol
import io.panelassistant.android.util.GuardDbMaintenanceTransport
import io.panelassistant.android.util.HelperBootstrapReply
import io.panelassistant.android.util.HelperCommandSession
import io.panelassistant.android.util.HelperCommandTransport
import io.panelassistant.android.util.HelperReplacementBuild
import io.panelassistant.android.util.HelperReplacementProbe
import io.panelassistant.android.util.IdentityAdmittingHelperClient
import io.panelassistant.android.util.MonotonicDeadline
import io.panelassistant.android.util.installBundledHelperReplacement
import io.panelassistant.android.util.releasedRetirementLeavesAdbAsIs
import io.panelassistant.android.util.retireBundledHelperIncumbent
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Panel Assistant leaves ADB as the panel's firmware and its owner have it (maintainer, 2026-11-16). A session
 * that grants local ADB no longer closes it; a direct upgrade from a pre-1.0.4 held lease preserves Keep ADB off
 * without reopening port 5555; and the owner's Network ADB switch works with a session up. The session runtime,
 * dispatcher and controller are production; only the root helper's socket is a stand-in. Built as the factory
 * builds the runtime when the owner has not chosen Keep ADB off.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class AdbLeftAsThePanelHasItTest : PanelRuntimeRig() {
    @Test fun aGrantedSessionLeavesFirmwareAdbOpenAndNeverAsksTheHelper() = panel(firmwareOpen = true) { rig, helper, runtime ->
        runtime.session("panel-assistant", true)
        runCurrent()
        advanceTimeBy(95_000)
        assertEquals("nothing arms a lease", 0, helper.arms)
        assertEquals("nothing renews one", 0, helper.beats)
        assertEquals("an unheld helper is never asked to reopen: that opens port 5555", 0, helper.recovers)
        assertTrue("ADB is still open, as the firmware had it", helper.listening)
        assertFalse(ManagedNetworkAdb.managed)
        assertFalse(rig.config.networkAdbEnabled)
    }

    @Test fun aGrantedSessionLeavesAdbClosedWhereTheOwnerHadItClosed() = panel(firmwareOpen = false) { _, helper, runtime ->
        runtime.session("panel-assistant", true)
        runCurrent()
        advanceTimeBy(95_000)
        assertEquals(0, helper.arms)
        assertEquals("never reopened", 0, helper.recovers)
        assertFalse("ADB stays closed: Panel Assistant opens nothing either", helper.listening)
    }

    @Test fun aPanelAnEarlierVersionClosedDirectlyUpgradingTo11EndsWithKeepAdbOffOn() = panel(firmwareOpen = true) { rig, helper, runtime ->
        // The helper still holds the lease a pre-1.0.4 app armed by itself before updating directly to 1.1.
        helper.holdLeftByEarlierVersion()
        assertFalse(helper.listening)
        rig.config.migrateLiveStore()
        runtime.session("panel-assistant", true)
        runCurrent()
        assertTrue("1.1 restores Keep ADB off instead of reopening ADB", rig.config.adbKeepOff)
        assertEquals("never reopens port 5555", 0, helper.recovers)
        assertEquals("adopts the closed lease under the new session nonce", 1, helper.arms)
        assertFalse("ADB stays closed", helper.listening)
        assertTrue(ManagedNetworkAdb.managed)
        advanceTimeBy(95_000)
        assertTrue("lease continues renewing", helper.beats > 0)
        assertFalse(helper.listening)
        // A reconnect keeps Keep ADB off without reopening ADB.
        runtime.session("reconnected", true)
        runCurrent()
        advanceTimeBy(35_000)
        assertEquals(0, helper.recovers)
        assertTrue(rig.config.adbKeepOff)
        assertFalse(helper.listening)
    }

    @Test fun aHeldPre104PanelWhosePanelAssistantDoesNotGrantLocalAdbStillRestoresKeepAdbOff() = panel(firmwareOpen = true) { rig, helper, runtime ->
        helper.holdLeftByEarlierVersion()
        rig.config.migrateLiveStore()
        runtime.session("older-panel-assistant", false)
        runCurrent()
        assertTrue(rig.config.adbKeepOff)
        assertEquals("never reopens ADB", 0, helper.recovers)
        assertFalse(helper.listening)
    }

    @Test fun aHeldPre104PanelWithNetworkAdbOnDoesNotTurnKeepAdbOffOn() = panel(
        firmwareOpen = true,
        initialPreferences = mapOf("network_adb" to true),
    ) { rig, helper, runtime ->
        helper.holdLeftByEarlierVersion()
        rig.config.migrateLiveStore()
        runtime.session("panel-assistant", true)
        runCurrent()
        assertFalse(rig.config.adbKeepOff)
        assertTrue(rig.config.networkAdbEnabled)
        assertEquals("returns the old lease so the owner's Network ADB ON works", 1, helper.recovers)
        assertTrue(helper.listening)
    }

    @Test fun directPre104UpgradeDefersWhile5555ClosedThenReplacesAndRearmsAfter300sExpiry() = runTest {
        val oldBuildId = "1".repeat(64)
        val newBuildId = BuildConfig.HELPER_BUILD_ID
        val sha = "5".repeat(64)
        val wire = IncumbentRecoveryWire(
            version = "HELPER version=1.17.0 proto=1.17",
            buildId = oldBuildId,
            managed = true,
            hold = false,
            listening = false,
        )
        val client = IdentityAdmittingHelperClient(wire, nowNs = { 0L })
        val endpoint = RootLocalAdbEndpoint(client)
        assertFalse("exact-build mutation admission still rejects 1.0.3 BUILDID", client.supportsAdbRecovery())
        assertNull("normal STATUS via openAdbRecoverySession rejects 1.0.3 BUILDID", endpoint.state())

        val prefs = fakePreferences(
            mapOf("device_local_shared_settings_system" to """{"adb_keep_off":"false"}"""),
        )
        val config = Config(prefs.instance)
        val scratch = scratchDirectory("pre104-released-boundary").toFile()
        val marker = NetworkAdbDisableTransitionMarker(scratch.resolve("adb-off"))
        var clock = 0L
        val root = object : RootShell by FakeRootShell() {
            override fun runOutputIsolatedBounded(cmd: String, maxBytes: Long, timeoutMs: Long): String? =
                if (cmd == "getprop init.svc.adbd") {
                    if (wire.listening) "running\n" else "stopped\n"
                } else null
        }
        var drainPending = false
        fun probe(): HelperReplacementProbe.Settled {
            if (drainPending) {
                drainPending = false
                // Released v1.0.3 retirement hands off to the 1.1 helper over the already-open 5555 listener.
                wire.buildId = newBuildId
                wire.version = "HELPER version=1.23.0 proto=1.23"
                wire.managed = false
                wire.hold = false
            }
            return HelperReplacementProbe.Settled(
                if (wire.buildId == newBuildId) HelperReplacementBuild.NEW else HelperReplacementBuild.OLD,
            )
        }
        val adb = AdbController(
            config,
            marker,
            root,
            daemon = client,
            directPropertyRead = { null },
            directListenerRead = { path ->
                val header = "  sl  local_address                         rem_address                           st\n"
                if (path == "/proc/net/tcp6" && wire.listening) {
                    header + "   1: 00000000000000000000000000000000:15B3 00000000000000000000000000000000:0000 0A\n"
                } else header
            },
            replacementProbe = { probe() },
            monotonicMs = { clock },
            waitMs = { clock += it; true },
        )
        val guardTransport = object : GuardDbMaintenanceTransport {
            override fun send(command: String): String? =
                if (command == GuardDbMaintenanceProtocol.APP_RETIRE_CAPABILITY_REQUEST) "ERR ARGS retire" else null

            override fun sendLong(command: String, timeoutMs: Long): DaemonLongResult {
                if (!command.startsWith("GUARDRETIRE APP ")) return DaemonLongResult.Reply("ERR ARGS retire")
                drainPending = true
                return DaemonLongResult.Reply("OK GUARDRETIRE 1 REQUESTED")
            }

            override fun sendFile(command: String, file: File, timeoutMs: Long): DaemonStreamResult =
                error("retirement streams no file")

            override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = null
        }
        var ensureRuns = 0
        var staged = 0
        fun runReleasedInstaller(): BundledHelperInstaller.Result {
            ensureRuns++
            adoptPre104AdbHoldFromIncumbent(config, client) { adb.hasPendingDisable() }
            return installBundledHelperReplacement(
                BundledHelperReplacementMode.GUARDED_RETIRE,
                newBuildId,
                oldBuildId,
                GuardDbMaintenanceProtocol.SelfIdentity(1, oldBuildId, oldBuildId),
                priorRecord = null,
                stage = { staged++; true },
                guarded = { admission ->
                    retireBundledHelperIncumbent(
                        admission,
                        GuardDbMaintenanceClient(guardTransport),
                        sha,
                        newBuildId,
                        oldBuildId,
                        probe = { probe() },
                        pause = {},
                        polls = 2,
                        adb = adb,
                        nonce = { "6".repeat(64) },
                    )
                },
                legacy = { error("Guard incumbent uses guarded retirement") },
                fresh = { error("incumbent is serving") },
                cleanup = { true },
                guardedCapability = GuardDbMaintenanceClient(guardTransport)::appRetireCapability,
                releasedLeavesAdbAsIs = {
                    releasedRetirementLeavesAdbAsIs(client.identityStatus(), adb::releasedRetirementLeavesAdbAsIs)
                },
            )
        }

        val runtime = LocalAdbRuntime(
            backgroundScope,
            endpoint,
            { JSONObject() },
            {
                refreshBundledHelperForKeepOff(
                    keepOff = { config.adbKeepOff },
                    canInstallBundledHelper = { true },
                    incumbentManaged = { client.incumbentAdbLeaseManaged() },
                    incumbentListening = { client.adbState()?.listener },
                    ensureBundledHelper = { runReleasedInstaller() },
                    currentHelperServing = { client.supportsAdbRecovery() },
                )
            },
            StandardTestDispatcher(testScheduler),
            daemon = client,
            keepOff = { config.adbKeepOff },
            helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
            migrationDue = { config.adbLeaseMigrationDue() },
            migrationComplete = { config.completeAdbLeaseMigration() },
            adoptLegacyHold = { config.adoptPre104AdbHoldIfEligible() },
        )
        try {
            // Startup ensureCurrent adopts Keep ADB off while 1.0.3 still holds 5555 closed, then defers replacement.
            assertEquals(BundledHelperInstaller.Result.DEFERRED_LEGACY, runReleasedInstaller())
            assertTrue("read-only incumbent STATUS adopted Keep ADB off", config.adbKeepOff)
            assertTrue("adopted Keep ADB off is this panel's own against All panels false", config.adbKeepOffOwn)
            assertEquals("no staging while 5555 is closed", 0, staged)
            assertEquals("only read-only STATUS reached 1.0.3 helper", listOf("STATUS"), wire.recoveryHeaders)
            assertFalse("ADB stayed closed", wire.listening)

            // Session ticks while 1.0.3 holds 5555 closed do not spam ensureCurrent or weaken admission.
            runtime.session("panel-assistant", true)
            runCurrent()
            advanceTimeBy(270_000)
            runCurrent()
            assertEquals("installer not re-invoked while 1.0.3 still holds 5555 closed", 1, ensureRuns)
            assertEquals(0, staged)
            assertTrue("no mutation reached 1.0.3 helper", wire.recoveryHeaders.all { it == "STATUS" })
            assertFalse(wire.listening)

            // At 300s the 1.0.3 lease expires and opens port 5555; next tick replaces 1.0.3 via real
            // GuardedRetireAdmission (now admitted over open 5555) and immediately arms 1.1 to close ADB.
            wire.managed = false
            wire.listening = true
            wire.recoveryHeaders.clear()

            advanceTimeBy(30_000)
            runCurrent()
            assertEquals("next tick invoked the real installer once 1.0.3 lapsed", 2, ensureRuns)
            assertEquals("real GuardedRetireAdmission staged and retired 1.0.3", 1, staged)
            assertEquals(newBuildId, wire.buildId)
            assertTrue("1.1 helper armed", wire.recoveryHeaders.any { it.startsWith("ARM ") })
            assertTrue("no RECOVER sent", wire.recoveryHeaders.none { it.startsWith("RECOVER ") })
            assertFalse("ADB closed again by 1.1 helper", wire.listening)
            assertTrue(ManagedNetworkAdb.managed)

            advanceTimeBy(30_000)
            runCurrent()
            assertTrue("subsequent renewal beats the 1.1 lease", wire.recoveryHeaders.any { it.startsWith("BEAT ") })
            assertFalse(wire.listening)
        } finally {
            scratch.deleteRecursively()
            ManagedNetworkAdb.managed = false
            ManagedNetworkAdb.recoveryHold = false
        }
    }

    @Test fun startupAdoptionFollowedByFailedFirstArmOnManagedHelperRetriesArmUntilAcknowledged() = runTest {
        val helper = Helper(firmwareOpen = true).apply {
            holdLeftByEarlierVersion()
            refuseArm = true
        }
        val wire = IncumbentRecoveryWire(
            version = "HELPER version=1.17.0 proto=1.17",
            buildId = "1".repeat(64),
            managed = true,
            hold = false,
            listening = false,
        )
        val fakePrefs = fakePreferences()
        val config = Config(fakePrefs.instance)
        // Mirrors BundledHelperInstaller.ensureCurrent adopting before LocalAdbRuntime is created.
        assertEquals(
            LegacyAdbHoldAdoption.ADOPTED,
            adoptPre104AdbHoldFromIncumbent(config, IdentityAdmittingHelperClient(wire, nowNs = { 0L })),
        )
        assertTrue(config.adbKeepOff)

        val runtime = LocalAdbRuntime(
            backgroundScope,
            helper,
            { JSONObject() },
            { false },
            StandardTestDispatcher(testScheduler),
            keepOff = { config.adbKeepOff },
            helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
            migrationDue = { config.adbLeaseMigrationDue() },
            migrationComplete = { config.completeAdbLeaseMigration() },
            adoptLegacyHold = { config.adoptPre104AdbHoldIfEligible() },
        )
        try {
            runtime.session("panel-assistant", true)
            runCurrent()
            assertEquals("first ARM attempted and failed", 1, helper.arms)
            assertEquals("must not send BEAT before ARM is acknowledged", 0, helper.beats)

            advanceTimeBy(30_000)
            runCurrent()
            assertEquals("second tick retries ARM while still unacknowledged", 2, helper.arms)
            assertEquals("still zero BEATs with unaccepted nonce", 0, helper.beats)

            // An ungranted rollback while ARM is still pending must skip BEAT instead of sending an unaccepted nonce.
            runtime.session("rollback", false)
            runCurrent()
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals("rollback does not arm without grant", 2, helper.arms)
            assertEquals("rollback must not send BEAT while ARM is pending", 0, helper.beats)

            // Reconnect granted while ARM still refuses, then recover on the periodic tick.
            runtime.session("panel-assistant-reconnected", true)
            runCurrent()
            assertEquals(3, helper.arms)
            assertEquals(0, helper.beats)

            helper.refuseArm = false
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals("periodic tick retries ARM and succeeds", 4, helper.arms)
            assertEquals(0, helper.beats)
            assertFalse(helper.listening)

            advanceTimeBy(30_000)
            runCurrent()
            assertEquals("only after ARM succeeds do periodic ticks send BEAT", 4, helper.arms)
            assertEquals(1, helper.beats)
            assertFalse(helper.listening)

            // Once ARM has succeeded, a retained rollback session continues renewing the acknowledged lease.
            runtime.session("rollback-after-arm", false)
            runCurrent()
            advanceTimeBy(30_000)
            runCurrent()
            assertEquals(4, helper.arms)
            assertEquals("acknowledged lease still renews across an ungranted rollback", 2, helper.beats)
            assertFalse(helper.listening)
        } finally {
            ManagedNetworkAdb.managed = false
            ManagedNetworkAdb.recoveryHold = false
        }
    }

    @Test fun sessionWithoutStartupAdoptionStillAdoptsAcrossOlderHelperBuildId() = runTest {
        val oldBuildId = "1".repeat(64)
        val wire = IncumbentRecoveryWire(
            version = "HELPER version=1.17.0 proto=1.17",
            buildId = oldBuildId,
            managed = true,
            hold = false,
            listening = false,
        )
        val client = IdentityAdmittingHelperClient(wire, nowNs = { 0L })
        val config = Config(fakePreferences().instance)
        val runtime = LocalAdbRuntime(
            backgroundScope,
            RootLocalAdbEndpoint(client),
            { JSONObject() },
            { client.supportsAdbRecovery() },
            StandardTestDispatcher(testScheduler),
            daemon = client,
            keepOff = { config.adbKeepOff },
            helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
            migrationDue = { config.adbLeaseMigrationDue() },
            migrationComplete = { config.completeAdbLeaseMigration() },
            adoptLegacyHold = { config.adoptPre104AdbHoldIfEligible() },
        )
        try {
            runtime.session("panel-assistant", true)
            runCurrent()
            assertTrue("LocalAdbRuntime adopts across mismatched 1.0.3 BUILDID when state is null", config.adbKeepOff)
            assertEquals(listOf("STATUS"), wire.recoveryHeaders)
            assertFalse(wire.listening)
        } finally {
            ManagedNetworkAdb.managed = false
            ManagedNetworkAdb.recoveryHold = false
        }
    }

    @Test fun adoptPre104HoldFromIncumbentPreservesHoldBeforeHelperRetirementAndRejectsNonQualifyingStates() {
        val oldBuildId = "1".repeat(64)
        val heldWire = IncumbentRecoveryWire(
            version = "HELPER version=1.17.0 proto=1.17",
            buildId = oldBuildId,
            managed = true,
            hold = false,
            listening = false,
        )
        val heldClient = IdentityAdmittingHelperClient(heldWire, nowNs = { 0L })

        val eligible = Config(
            fakePreferences(
                mapOf("device_local_shared_settings_system" to """{"adb_keep_off":"false"}"""),
            ).instance,
        )
        assertEquals(LegacyAdbHoldAdoption.ADOPTED, adoptPre104AdbHoldFromIncumbent(eligible, heldClient))
        assertTrue("Keep ADB off persisted before helper retirement", eligible.adbKeepOff)
        assertTrue("staged as this panel's own against All panels false", eligible.adbKeepOffOwn)
        assertEquals(listOf("STATUS"), heldWire.recoveryHeaders)

        // Eligibility gates prevent adopting over Hardened mode, owner choices, or a pending disable.
        for (ineligiblePrefs in listOf(
            mapOf("device_local_hardened_security" to true),
            mapOf("network_adb" to true),
            mapOf("adb_keep_off" to false),
            mapOf("device_local_adb_lease_given_back_v1" to true),
        )) {
            val cfg = Config(fakePreferences(ineligiblePrefs).instance)
            assertEquals(LegacyAdbHoldAdoption.INELIGIBLE, adoptPre104AdbHoldFromIncumbent(cfg, heldClient))
            assertFalse(cfg.adbKeepOff)
        }
        val pendingDisable = Config(fakePreferences().instance)
        assertEquals(
            LegacyAdbHoldAdoption.INELIGIBLE,
            adoptPre104AdbHoldFromIncumbent(pendingDisable, heldClient) { true },
        )
        assertFalse(pendingDisable.adbKeepOff)

        // Wire checks: unmanaged, held for recovery, pre-1.16, UNAVAILABLE, ERR, or mismatched READY build ID never adopt.
        val nonManagedWires = listOf(
            IncumbentRecoveryWire("HELPER version=1.17.0 proto=1.17", oldBuildId, managed = false, hold = false, listening = true),
            IncumbentRecoveryWire("HELPER version=1.17.0 proto=1.17", oldBuildId, managed = true, hold = true, listening = true),
            IncumbentRecoveryWire("HELPER version=1.15.0 proto=1.15", oldBuildId, managed = true, hold = false, listening = false),
            IncumbentRecoveryWire("HELPER version=1.17.0 proto=1.17", oldBuildId, managed = true, hold = false, listening = false, rawStatusReply = "UNAVAILABLE busy\n"),
            IncumbentRecoveryWire("HELPER version=1.17.0 proto=1.17", oldBuildId, managed = true, hold = false, listening = false, rawStatusReply = "ERR\n"),
            IncumbentRecoveryWire("HELPER version=1.17.0 proto=1.17", oldBuildId, managed = true, hold = false, listening = false, rawStatusReply = "READY 1 ${"2".repeat(64)} 1 0 0\n"),
        )
        for (wire in nonManagedWires) {
            val cfg = Config(fakePreferences().instance)
            val client = IdentityAdmittingHelperClient(wire, nowNs = { 0L })
            assertEquals(LegacyAdbHoldAdoption.INELIGIBLE, adoptPre104AdbHoldFromIncumbent(cfg, client))
            assertFalse(cfg.adbKeepOff)
        }
    }

    @Test fun failedImmediateArmAfterPre104AdoptionRetriesArmInsteadOfSendingBeat() = panel(firmwareOpen = true) { rig, helper, runtime ->
        helper.holdLeftByEarlierVersion()
        helper.refuseArm = true
        rig.config.migrateLiveStore()
        runtime.session("panel-assistant", true)
        runCurrent()
        assertTrue("Keep ADB off was adopted", rig.config.adbKeepOff)
        assertEquals("never reopens ADB", 0, helper.recovers)
        assertEquals("attempted immediate ARM once", 1, helper.arms)
        assertEquals("did not send BEAT", 0, helper.beats)
        assertFalse(helper.listening)

        helper.refuseArm = false
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("next periodic tick retries ARM rather than sending BEAT with an unaccepted nonce", 2, helper.arms)
        assertEquals("no BEAT before ARM succeeds", 0, helper.beats)
        assertEquals(0, helper.recovers)
        assertFalse(helper.listening)

        advanceTimeBy(30_000)
        runCurrent()
        assertEquals("after ARM succeeds, subsequent ticks BEAT", 2, helper.arms)
        assertEquals(1, helper.beats)
        assertFalse(helper.listening)
    }

    @Test fun failedPersistenceDuringPre104AdoptionDefersInsteadOfReopeningAdb() = panel(
        firmwareOpen = true,
        commitSucceeds = false,
    ) { rig, helper, runtime, fakePrefs ->
        helper.holdLeftByEarlierVersion()
        runtime.session("panel-assistant", true)
        runCurrent()
        assertFalse("persistence failed so Keep ADB off is not stored yet", rig.config.adbKeepOff)
        assertTrue("migration stays pending for retry", rig.config.adbLeaseMigrationDue())
        assertEquals("failed persistence must defer instead of calling RECOVER", 0, helper.recovers)
        assertFalse("ADB stays closed", helper.listening)

        fakePrefs.commitsSucceed.set(true)
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue("next tick retries and persists Keep ADB off", rig.config.adbKeepOff)
        assertEquals("arms under the new session nonce", 1, helper.arms)
        assertEquals("never reopened ADB", 0, helper.recovers)
        assertFalse(helper.listening)
    }

    @Test fun interrupted1011RemovalOnANeverHeldPanelDoesNotInventKeepAdbOff() = panel(
        firmwareOpen = true,
        initialPreferences = mapOf(
            "device_local_adb_lease_given_back_v1" to true,
            "device_local_adb_opened_by_helper" to true,
        ),
    ) { rig, helper, runtime ->
        rig.config.migrateLiveStore()
        assertFalse("must not invent Keep ADB off from adb_opened_by_helper alone", rig.config.adbKeepOff)
        runtime.session("panel-assistant", true)
        runCurrent()
        advanceTimeBy(95_000)
        assertFalse(rig.config.adbKeepOff)
        assertEquals(0, helper.arms)
        assertEquals(0, helper.recovers)
        assertTrue("ADB stays open on a never-held panel", helper.listening)
    }

    @Test fun adoptedKeepAdbOffRunsOnceAndNeverOverridesALaterOwnerOff() = panel(firmwareOpen = true) { rig, helper, runtime ->
        helper.holdLeftByEarlierVersion()
        rig.config.migrateLiveStore()
        runtime.session("panel-assistant", true)
        runCurrent()
        assertTrue(rig.config.adbKeepOff)
        assertTrue(rig.config.setAdbKeepOff(false))
        rig.config.migrateLiveStore()
        runtime.session("reconnected", true)
        runCurrent()
        assertFalse("a later restart or reconnect never re-enables Keep ADB off", rig.config.adbKeepOff)
    }

    @Test fun directPre104UpgradeUnhealthyAtStartupArmsOnFirstHealthyRenewal() {
        var healthy = false
        panel(firmwareOpen = true, healthy = { healthy }) { rig, helper, runtime ->
            helper.holdLeftByEarlierVersion()
            rig.config.migrateLiveStore()
            runtime.session("panel-assistant", true)
            runCurrent()
            assertTrue("adopts Keep ADB off immediately without reopening ADB", rig.config.adbKeepOff)
            assertEquals(0, helper.recovers)
            assertEquals("unhealthy startup defers arm", 0, helper.arms)
            healthy = true
            advanceTimeBy(35_000)
            assertEquals("first healthy renewal arms with the new session nonce", 1, helper.arms)
            assertEquals(0, helper.recovers)
            assertFalse(helper.listening)
            advanceTimeBy(35_000)
            assertTrue("subsequent renewals beat the armed nonce", helper.beats > 0)
            assertFalse(helper.listening)
        }
    }

    @Test fun theOwnersNetworkAdbSwitchFromHomeAssistantWorksWhileTheSessionIsUp() = panel(firmwareOpen = false) { rig, helper, runtime ->
        runtime.session("panel-assistant", true)
        runCurrent()
        assertEquals(PanelAssistantCommandResult.Applied, submitNative(rig, "network_adb", "on"))
        assertTrue(rig.config.networkAdbEnabled)
        assertTrue(helper.listening)
        advanceTimeBy(10 * 60_000L)
        assertTrue("no renewal closes it, however long the session stays up", helper.listening)
        assertEquals(0, helper.arms + helper.beats)
    }

    @Test fun aFormerlyHardenedInstallationLeavesUnheldAdbAsThePanelHasIt() {
        for (firmwareOpen in listOf(false, true)) panel(firmwareOpen, legacyHardened = true) { _, helper, runtime ->
            runtime.session("panel-assistant", true)
            runCurrent()
            advanceTimeBy(95_000)
            assertEquals(firmwareOpen, helper.listening)
            assertEquals(0, helper.arms + helper.beats + helper.recovers)
        }
    }

    private fun panel(
        firmwareOpen: Boolean,
        legacyHardened: Boolean = false,
        initialPreferences: Map<String, Any> = emptyMap(),
        healthy: suspend () -> Boolean = { true },
        body: suspend TestScope.(Rig, Helper, LocalAdbRuntime) -> Unit,
    ) = panel(firmwareOpen, legacyHardened, initialPreferences, healthy, commitSucceeds = true) { rig, helper, runtime, _ ->
        body(rig, helper, runtime)
    }

    private fun panel(
        firmwareOpen: Boolean,
        legacyHardened: Boolean = false,
        initialPreferences: Map<String, Any> = emptyMap(),
        healthy: suspend () -> Boolean = { true },
        commitSucceeds: Boolean,
        body: suspend TestScope.(Rig, Helper, LocalAdbRuntime, FakePreferences) -> Unit,
    ) = runTest {
        val helper = Helper(firmwareOpen)
        val root = FakeRootShell(available = true, runResult = true, onRun = { command ->
            if (command.contains("setprop persist.adb.tcp.port 5555")) helper.listening = true
        })
        val prefs = mutableMapOf<String, Any?>("device_local_hardened_security" to legacyHardened)
        prefs.putAll(initialPreferences)
        val fakePrefs = fakePreferences(prefs, commitSucceeds = commitSucceeds)
        val config = Config(fakePrefs.instance)
        val rig = rig(sharedConfig = config, adbRoot = root)
        val runtime = LocalAdbRuntime(
            backgroundScope, helper, { JSONObject() }, { false },
            StandardTestDispatcher(testScheduler),
            healthy = healthy,
            keepOff = { config.adbKeepOff },
            helperOpened = { open -> io.panelassistant.android.control.adbOpenedByHelper(config, open) },
            migrationDue = { config.adbLeaseMigrationDue() },
            migrationComplete = { config.completeAdbLeaseMigration() },
            adoptLegacyHold = { config.adoptPre104AdbHoldIfEligible() },
        )
        try {
            body(rig, helper, runtime, fakePrefs)
        } finally {
            rig.close()
            ManagedNetworkAdb.managed = false
            ManagedNetworkAdb.recoveryHold = false
        }
    }

    /** Fake helper wire that speaks VERSION + BUILDID + ADB recovery exchanges for testing old/new helper builds. */
    private class IncumbentRecoveryWire(
        var version: String,
        var buildId: String,
        var managed: Boolean,
        var hold: Boolean,
        var listening: Boolean,
        var rawStatusReply: String? = null,
    ) : HelperCommandTransport {
        val recoveryHeaders = mutableListOf<String>()
        private var nonce = if (managed) "pre-104-nonce" else ""

        override fun open(): HelperCommandSession = object : HelperCommandSession {
            override fun bootstrap(command: String, deadline: MonotonicDeadline): HelperBootstrapReply = when (command) {
                "VERSION" -> HelperBootstrapReply.Line(version)
                "BUILDID" -> HelperBootstrapReply.Line("BUILDID $buildId")
                else -> HelperBootstrapReply.Line("ERR")
            }

            override fun adbRecoveryExchange(
                header: String,
                payload: ByteArray,
                timeoutMs: Int,
                submit: (() -> Unit) -> Boolean,
            ): ByteArray? {
                if (!submit { recoveryHeaders += header }) return null
                return when {
                    header == "STATUS" -> (rawStatusReply ?: "READY 1 $buildId ${if (managed) 1 else 0} ${if (hold) 1 else 0} 0\n")
                        .toByteArray(Charsets.US_ASCII)
                    header.startsWith("ARM ") -> {
                        nonce = header.removePrefix("ARM ")
                        managed = true; hold = false; listening = false
                        "OK\n".toByteArray(Charsets.US_ASCII)
                    }
                    header.startsWith("BEAT ") -> {
                        val ok = managed && !hold && header.removePrefix("BEAT ") == nonce
                        (if (ok) "OK\n" else "ERR\n").toByteArray(Charsets.US_ASCII)
                    }
                    header.startsWith("RECOVER ") -> {
                        nonce = header.removePrefix("RECOVER ")
                        managed = false; hold = true; listening = true
                        "OK\n".toByteArray(Charsets.US_ASCII)
                    }
                    else -> "ERR\n".toByteArray(Charsets.US_ASCII)
                }
            }

            override fun send(cmd: String): String? = null
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult = DaemonLongResult.NotSubmitted
            override fun sendFile(cmd: String, source: File, timeoutMs: Long): DaemonStreamResult = DaemonStreamResult.NotSubmitted
            override fun sendBytes(cmd: String, maxBytes: Long): ByteArray? = when (cmd) {
                "ADBSTATE" -> "PROPS=${if (listening) 1 else 0} LISTEN=${if (listening) 1 else 0}\n"
                    .toByteArray(Charsets.US_ASCII)
                else -> null
            }
            override fun readLogcatLine(): String? = null
            override fun backupCompanion(packageName: String, cacheDir: File, timeoutMs: Long, hold: Boolean) =
                CompanionHelperProtocol.BackupResult.NotSubmitted
            override fun restoreCompanion(
                packageName: String,
                files: Map<String, File>,
                timeoutMs: Long,
                expected: CompanionHelperProtocol.LiveDigest?,
            ) = CompanionHelperProtocol.RestoreResult.NOT_SUBMITTED
            override fun close() = Unit
        }
    }

    /** The root helper's recovery socket as seen from the app: a lease that stops ADB, renewals, and recovery
     *  that reopens it on port 5555 with a hold this nonce owns. */
    internal class Helper(firmwareOpen: Boolean) : LocalAdbEndpoint {
        var listening = firmwareOpen
        private var managed = false
        private var hold = false
        private var nonce = ""
        var arms = 0
            private set
        var beats = 0
            private set
        var recovers = 0
            private set
        var renewals = 0
            private set
        var refuseArm = false
        var refuseRecovery = false
        /** Runs after the reopen was submitted and before its reply returns. */
        var afterRecoverSubmit: () -> Unit = {}
        /** Runs while any lease request (arm, beat or recover) is in flight: after it was submitted, before its
         *  reply returns. */
        var duringRequest: (String) -> Unit = {}
        /** The helper acts on a request only as it replies, after [duringRequest], instead of as it is submitted. */
        var actsAtReply = false
        fun holdLeftByEarlierVersion() { managed = true; listening = false; nonce = "earlier-version" }
        /** The helper's own five-minute lapse: it reopens ADB and holds nothing. */
        fun lapse() { managed = false; hold = false; listening = true }
        fun replace(reopenUnmanaged: Boolean) {
            if (managed || reopenUnmanaged) listening = true
            managed = false
            hold = false
            nonce = ""
        }
        override fun state() = LocalAdbState(managed, hold)
        override fun arm(nonce: String): Boolean { arms++; return armNow(nonce) }
        override fun arm(nonce: String, submit: (() -> Unit) -> Boolean): Boolean =
            request("arm", submit, { arms++ }) { armNow(nonce) }
        private fun armNow(nonce: String): Boolean {
            if (refuseArm) return false
            if (nonce != this.nonce) { this.nonce = nonce; hold = false }
            if (hold) return false
            managed = true; listening = false
            return true
        }
        override fun beat(nonce: String): Boolean { beats++; return beatNow(nonce) }
        override fun beat(nonce: String, submit: (() -> Unit) -> Boolean): Boolean =
            request("beat", submit, { beats++ }) { beatNow(nonce) }
        private fun beatNow(nonce: String): Boolean {
            if (!managed || hold || nonce != this.nonce) return false
            listening = false
            return true
        }
        override fun renew(nonce: String, submit: (() -> Unit) -> Boolean): Boolean =
            request("renew", submit, { renewals++ }) { managed && !hold && !listening && nonce == this.nonce }
        override fun recover(nonce: String, submit: (() -> Unit) -> Boolean): Boolean? {
            var answer = false
            if (!submit {
                recovers++
                if (!actsAtReply) answer = recoverNow(nonce)
            }) return null
            afterRecoverSubmit()
            duringRequest("recover")
            if (actsAtReply) answer = recoverNow(nonce)
            return answer
        }
        private fun recoverNow(nonce: String): Boolean {
            if (!refuseRecovery) { this.nonce = nonce; hold = true; managed = false; listening = true }
            return !refuseRecovery
        }
        private fun request(name: String, submit: (() -> Unit) -> Boolean, count: () -> Unit, act: () -> Boolean): Boolean {
            var answer = false
            if (!submit { count(); if (!actsAtReply) answer = act() }) return false
            duringRequest(name)
            if (actsAtReply) answer = act()
            return answer
        }
        override fun shell(command: ByteArray, timeoutMs: Int, submit: (() -> Unit) -> Boolean): JSONObject? =
            error("this test runs no maintenance shell")
    }
}
