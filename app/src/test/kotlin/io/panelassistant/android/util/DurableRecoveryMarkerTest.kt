package io.panelassistant.android.util

import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.testsupport.scratchDirectory
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DurableRecoveryMarkerTest {
    @Test fun failedRecoveryKeepsMarkerForTheNextProcess() {
        val dir = scratchDirectory("navbar-recovery-test").toFile()
        try {
            val marker = DurableRecoveryMarker(dir.resolve("pending"))
            assertTrue(marker.arm())

            assertFalse(marker.recoverIfArmed { false })
            assertTrue(marker.isArmed())
            assertTrue(DurableRecoveryMarker(dir.resolve("pending")).isArmed())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun successfulRecoveryClearsMarkerDurably() {
        val dir = scratchDirectory("navbar-recovery-test").toFile()
        try {
            val file = dir.resolve("pending")
            val marker = DurableRecoveryMarker(file)
            assertTrue(marker.arm())
            assertTrue(marker.recoverIfArmed { true })
            assertFalse(marker.isArmed())
            assertTrue(DurableRecoveryMarker(file).recoverIfArmed { error("already resolved") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun anArmedMarkerSurvivesAPowerCut() {
        val arm = PowerCut { root, files -> DurableRecoveryMarker(File(root, "state/pending"), files).arm() }
        arm.afterEveryStep { if (it.returned != null) assertTrue(marker(it.root).isArmed()) }
        arm.whenEveryStepIsRefused { if (it.returned!!.getOrThrow()) assertTrue(marker(it.root).isArmed()) }
    }

    /** An earlier process renamed the marker into place and ended before it synced the name. */
    @Test fun armingAnExistingMarkerMakesItsNameSurvive() {
        PowerCut { root, files ->
            files.writeAndSync(File(root, "staged"), byteArrayOf(1))
            files.atomicRename(File(root, "staged"), File(root, "pending"))
            assertTrue(DurableRecoveryMarker(File(root, "pending"), files).arm())
        }.afterEveryStep { if (it.returned != null) assertTrue(DurableRecoveryMarker(File(it.root, "pending")).isArmed()) }
    }

    @Test fun aClearedMarkerDoesNotComeBackAfterAPowerCut() {
        val clear = PowerCut(prepare = { assertTrue(marker(it).arm()) }) { root, files ->
            DurableRecoveryMarker(File(root, "state/pending"), files).clear()
        }
        clear.afterEveryStep { if (it.returned != null) assertFalse(marker(it.root).isArmed()) }
        clear.whenEveryStepIsRefused { if (it.returned!!.getOrThrow()) assertFalse(marker(it.root).isArmed()) }
    }

    private fun marker(root: File) = DurableRecoveryMarker(File(root, "state/pending"))
}
