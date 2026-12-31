package io.panelassistant.android.control

import io.panelassistant.android.testsupport.scratchDirectory

import io.panelassistant.android.LiveSettingRequestOutcome
import io.panelassistant.android.platform.RootShell
import io.panelassistant.android.util.DeviceFiles
import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.DurableRecoveryMarker
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KioskPolicyRecoveryTest {
    @Test fun aLockWithoutLiveRootTouchesNothing() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val root = RecordingRoot(availableResult = { false }, result = { false })
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(directory.resolve("status.pending")),
                DurableRecoveryMarker(directory.resolve("immersive.pending")),
            )

            assertEquals(LiveSettingRequestOutcome.KIOSK_ROOT, recovery.enable())
            assertTrue(directory.listFiles().orEmpty().isEmpty())
            assertTrue(root.commands.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun aFailedLockIsUndoneAndStaysOwedUntilAndroidConfirmsIt() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val immersiveFile = directory.resolve("immersive.pending")
            var policy = "immersive.full=*"
            val root = RecordingRoot(
                result = { command -> command != KioskPolicyRecovery.IMMERSIVE_ON },
                output = { policy },
            )
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(directory.resolve("status.pending")),
                DurableRecoveryMarker(immersiveFile),
            )

            assertEquals(LiveSettingRequestOutcome.KIOSK_POLICY, recovery.enable())
            assertEquals(
                listOf(
                    KioskPolicyRecovery.IMMERSIVE_ON,
                    KioskPolicyRecovery.IMMERSIVE_OFF,
                    KioskPolicyRecovery.IMMERSIVE_READBACK,
                ),
                root.commands,
            )
            assertTrue(immersiveFile.isFile)

            policy = "null"
            assertTrue(recovery.disable())
            assertFalse(immersiveFile.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun switchingOnAgainLeavesAnActiveLockAloneWhenItsMarkerCannotBeSaved() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            var diskFails = false
            val files = object : DurableFiles by DeviceFiles {
                override fun syncDirectory(directory: File) {
                    if (diskFails) throw IOException("sync failed")
                    DeviceFiles.syncDirectory(directory)
                }
            }
            val immersiveFile = directory.resolve("immersive.pending")
            val root = RecordingRoot(result = { true })
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(directory.resolve("status.pending")),
                DurableRecoveryMarker(immersiveFile, files),
            )
            assertEquals(null, recovery.enable())

            diskFails = true
            assertEquals(LiveSettingRequestOutcome.KIOSK_MARKER, recovery.enable())
            assertEquals(listOf(KioskPolicyRecovery.IMMERSIVE_ON), root.commands)
            assertTrue(immersiveFile.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun enableArmsImmersiveBeforeMutationAndDisableClearsOnlyAfterPositiveRecovery() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val statusFile = directory.resolve("status.pending")
            val immersiveFile = directory.resolve("immersive.pending")
            val root = RecordingRoot(result = { command ->
                when (command) {
                    KioskPolicyRecovery.IMMERSIVE_ON -> immersiveFile.isFile
                    else -> true
                }
            })
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(statusFile),
                DurableRecoveryMarker(immersiveFile),
            )

            assertEquals(null, recovery.enable())
            assertFalse(statusFile.exists())
            assertTrue(immersiveFile.isFile)
            assertTrue(recovery.disable())
            assertFalse(statusFile.exists())
            assertFalse(immersiveFile.exists())
            assertEquals(
                listOf(
                    KioskPolicyRecovery.IMMERSIVE_ON,
                    KioskPolicyRecovery.IMMERSIVE_OFF,
                    KioskPolicyRecovery.IMMERSIVE_READBACK,
                ),
                root.commands,
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun absentOwnershipNeedsNoRootCommand() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val root = RecordingRoot(result = { false })
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(directory.resolve("status.pending")),
                DurableRecoveryMarker(directory.resolve("immersive.pending")),
            )

            assertTrue(recovery.disable())
            assertTrue(root.commands.isEmpty())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun failedRecoveryRetainsItsMarkerForRetry() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val statusFile = directory.resolve("status.pending")
            val statusMarker = DurableRecoveryMarker(statusFile)
            assertTrue(statusMarker.arm())
            val root = RecordingRoot(result = { command -> command != KioskPolicyRecovery.STATUS_BAR_OFF })
            val recovery = KioskPolicyRecovery(
                root,
                statusMarker,
                DurableRecoveryMarker(directory.resolve("immersive.pending")),
            )

            assertFalse(recovery.disable())
            assertTrue(statusFile.isFile)
            assertEquals(listOf(KioskPolicyRecovery.STATUS_BAR_OFF), root.commands)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test fun successfulImmersiveOffCommandWithoutAffirmativeReadbackRetainsRecoveryEvidence() {
        val directory = scratchDirectory("kiosk-policy-test").toFile()
        try {
            val immersiveFile = directory.resolve("immersive.pending")
            val immersiveMarker = DurableRecoveryMarker(immersiveFile)
            assertTrue(immersiveMarker.arm())
            val root = RecordingRoot(
                result = { true },
                output = { command ->
                    if (command == KioskPolicyRecovery.IMMERSIVE_READBACK) "immersive.full=*" else null
                },
            )
            val recovery = KioskPolicyRecovery(
                root,
                DurableRecoveryMarker(directory.resolve("status.pending")),
                immersiveMarker,
            )

            assertFalse(recovery.disable())
            assertTrue(immersiveFile.isFile)
        } finally {
            directory.deleteRecursively()
        }
    }

    private class RecordingRoot(
        private val availableResult: () -> Boolean = { true },
        private val result: (String) -> Boolean,
        private val output: (String) -> String? = { command ->
            when (command) {
                KioskPolicyRecovery.IMMERSIVE_READBACK -> "null"
                else -> null
            }
        },
    ) : RootShell {
        val commands = mutableListOf<String>()
        override fun available(): Boolean = availableResult()
        override fun run(cmd: String): Boolean = result(cmd).also { commands += cmd }
        override fun runOutput(cmd: String): String? = output(cmd).also { commands += cmd }
        override fun runBytes(cmd: String): ByteArray? = null
    }
}
