package io.panelassistant.android.util

import io.panelassistant.android.Config
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.NetworkAdbDisableTransitionMarker
import io.panelassistant.android.fakePreferences
import io.panelassistant.android.platform.DaemonLongResult
import io.panelassistant.android.platform.DaemonStreamResult
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.BundledHelperShellFixtures.incumbentBuild
import io.panelassistant.android.util.BundledHelperShellFixtures.stagedBuild
import io.panelassistant.android.util.GuardDbMaintenanceProtocol.AppRetireTicket
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BundledHelperRetirementRetryTest {
    @Test fun `persisted ticket fences a late first retire before a later install`() {
        for (interruptedBeforeSend in listOf(true, false)) {
            val rig = RetirementRig(ownerOn = !interruptedBeforeSend)
            if (interruptedBeforeSend) {
                val stopped = runCatching { rig.install(beforeRetire = { error("app stopped") }) }
                assertEquals("app stopped", stopped.exceptionOrNull()?.message)
            } else {
                rig.loseBusyReply = true
                assertEquals(BundledHelperInstaller.Result.FAILED, rig.install())
            }
            val delayed = requireNotNull(rig.outstanding)
            assertEquals(rig.builds, rig.controller().pendingReplacement())

            rig.fenceReply = FenceReply.WRONG_NONCE
            rig.controller().retryPendingReplacement()
            assertEquals(rig.builds, rig.controller().pendingReplacement())
            assertEquals(BundledHelperInstaller.Result.FAILED, rig.install())
            assertEquals(1, rig.stages)

            rig.fenceReply = FenceReply.AVAILABLE
            assertEquals(BundledHelperInstaller.Result.INSTALLED, rig.install(beforeStage = {
                // Deliver the delayed first RETIRE while staging the next attempt. A fresh ticket
                // has not been issued yet, so native rotation cannot accidentally mask a missing fence.
                assertEquals(
                    GuardDbMaintenanceProtocol.AppRetireResult.Rejected("STALE", "replacement"),
                    rig.client.retireAppPreservingAdb(delayed, rig.stagedSha, stagedBuild),
                )
            }))
            assertEquals(2, rig.stages)
            assertNull(rig.controller().pendingReplacement())
            rig.assertAdbUnchanged()
        }
    }

    @Test fun `lost fence reply and failed app writes remain recoverable through normal callers`() {
        val rig = RetirementRig(ownerOn = true)
        rig.preferences.commitsSucceed.set(false)
        assertEquals(BundledHelperInstaller.Result.FAILED, rig.install())
        assertEquals(0, rig.retireCalls)
        assertNull(rig.controller().pendingReplacement())

        rig.preferences.commitsSucceed.set(true)
        rig.loseBusyReply = true
        assertEquals(BundledHelperInstaller.Result.FAILED, rig.install())
        assertEquals(rig.builds, rig.controller().pendingReplacement())

        rig.fenceReply = FenceReply.LOST
        rig.controller().retryPendingReplacement()
        assertNull("native ticket was fenced before the lost reply", rig.outstanding)
        assertEquals(rig.builds, rig.controller().pendingReplacement())

        rig.fenceReply = FenceReply.AVAILABLE
        rig.preferences.commitsSucceed.set(false)
        rig.controller().retryPendingReplacement()
        assertEquals(rig.builds, rig.controller().pendingReplacement())

        rig.preferences.commitsSucceed.set(true)
        rig.controller().retryPendingReplacement()
        assertNull(rig.controller().pendingReplacement())
        assertEquals(BundledHelperInstaller.Result.INSTALLED, rig.install())
        rig.assertAdbUnchanged()
    }

    private enum class FenceReply { AVAILABLE, LOST, WRONG_NONCE, HOLD }

    private class RetirementRig(private val ownerOn: Boolean) : GuardDbMaintenanceTransport {
        val preferences = fakePreferences()
        private val config = Config(preferences.instance)
        private val marker = NetworkAdbDisableTransitionMarker(scratchDirectory("helper-ticket").resolve("adb-off").toFile())
        private val root = FakeRootShell()
        val builds = AdbController.ReplacementBuilds(stagedBuild, incumbentBuild)
        val stagedSha = "c".repeat(64)
        val client = GuardDbMaintenanceClient(this)
        var fenceReply = FenceReply.HOLD
        var outstanding: AppRetireTicket? = null
        var stages = 0
        var retireCalls = 0
        var loseBusyReply = false
        private var serving = HelperReplacementBuild.OLD
        private var issued = 0

        init {
            check(config.setNetworkAdbEnabled(ownerOn))
            check(config.setNetworkAdbExplicitOff(!ownerOn))
        }

        fun controller() = AdbController(
            Config(preferences.instance), marker, root,
            directListenerRead = { error("a preserving replacement must not observe or attribute an ADB listener") },
            waitMs = { true },
            replacementProbe = { HelperReplacementProbe.Settled(serving) },
            reconcileRetirement = client::fenceAppRetireTicket,
        )

        fun install(beforeStage: () -> Unit = {}, beforeRetire: () -> Unit = {}) = installBundledHelperReplacement(
            BundledHelperReplacementMode.GUARDED_RETIRE,
            stagedBuild, incumbentBuild,
            GuardDbMaintenanceProtocol.SelfIdentity(1, incumbentBuild, incumbentBuild),
            priorRecord = null,
            stage = { beforeStage(); stages++; true },
            guardedCapability = client::appRetireCapability,
            guarded = { prepare ->
                executeBundledHelperReplacement(
                    issueTicket = { client.issueAppRetireTicket(freshBundledHelperReplacementNonce(), incumbentBuild) },
                    retire = { ticket ->
                        beforeRetire()
                        client.retireAppPreservingAdb(requireNotNull(ticket), stagedSha, stagedBuild)
                    },
                    probe = { HelperReplacementProbe.Settled(serving) },
                    adbBuilds = builds,
                    pause = {},
                    polls = 2,
                    adb = controller(),
                    prepare = prepare,
                )
            },
            legacy = { error("a Guard helper cannot use legacy takeover") },
            fresh = { error("the incumbent is serving") },
            cleanup = { true },
        )

        fun assertAdbUnchanged() {
            assertEquals(ownerOn, config.networkAdbEnabled)
            assertEquals(!ownerOn, config.networkAdbExplicitOff)
            assertFalse(config.adbOpenedByHelper)
            assertFalse(marker.isPending())
            assertTrue(root.ran.isEmpty())
        }

        override fun send(command: String): String? {
            val fields = command.split(' ')
            return when (fields[1]) {
                "APP_CAPS" -> "OK GUARDRETIRE 3 APP_PRESERVE"
                "APP_TICKET" -> {
                    assertEquals(incumbentBuild, fields[3])
                    val permit = (++issued).toString(16).padStart(64, '0')
                    outstanding = AppRetireTicket(fields[2], permit)
                    "OK GUARDRETIRE 3 TICKET ${fields[2]} $permit"
                }
                "APP_RECONCILE" -> {
                    assertEquals(incumbentBuild, fields[4])
                    val ticket = AppRetireTicket(fields[2], fields[3])
                    when (fenceReply) {
                        FenceReply.HOLD -> "ERR HOLD replacement"
                        FenceReply.WRONG_NONCE -> "OK GUARDRETIRE 3 FENCED ${"f".repeat(64)} ${ticket.permit}"
                        FenceReply.AVAILABLE, FenceReply.LOST -> {
                            if (outstanding == ticket) outstanding = null
                            "OK GUARDRETIRE 3 FENCED ${ticket.nonce} ${ticket.permit}".takeIf {
                                fenceReply == FenceReply.AVAILABLE
                            }
                        }
                    }
                }
                else -> error("unexpected request $command")
            }
        }

        override fun sendLong(command: String, timeoutMs: Long): DaemonLongResult {
            val fields = command.split(' ')
            assertEquals("APP_PRESERVE", fields[1])
            assertEquals(stagedSha, fields[3])
            assertEquals(stagedBuild, fields[4])
            retireCalls++
            if (outstanding != AppRetireTicket(fields[2], fields[5])) {
                return DaemonLongResult.Reply("ERR STALE replacement")
            }
            if (loseBusyReply) {
                loseBusyReply = false
                return DaemonLongResult.Indeterminate
            }
            outstanding = null
            serving = HelperReplacementBuild.NEW
            return DaemonLongResult.Reply("OK GUARDRETIRE 1 REQUESTED")
        }

        override fun sendFile(command: String, file: File, timeoutMs: Long): DaemonStreamResult = error("unexpected upload")

        override fun sendBytesBounded(command: String, maxBytes: Long): ByteArray? = error("unexpected download")
    }
}
