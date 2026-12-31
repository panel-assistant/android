package io.panelassistant.android.testsupport

import io.panelassistant.android.util.DurableFiles
import io.panelassistant.android.util.replace
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The test file system must show the faults it exists for, or a green run of a writer means nothing. */
class PowerCutTest {
    private val old: (File) -> Unit = { File(it, "saved").writeText("old!") }

    private fun found(write: (File, DurableFiles) -> Unit): Set<String?> = mutableSetOf<String?>().also { found ->
        PowerCut(old, write).afterEveryStep { found += File(it.root, "saved").takeIf(File::exists)?.readText() }
    }

    private fun foundOnceReturned(write: (File, DurableFiles) -> Unit): Set<String?> = mutableSetOf<String?>().also { found ->
        PowerCut(old, write).afterEveryStep { if (it.returned != null) found += File(it.root, "saved").takeIf(File::exists)?.readText() }
    }

    @Test fun replacingAFileLeavesTheOldBytesOrTheNewOnes() {
        assertEquals(setOf("old!", "new!"), found { root, files -> files.replace(File(root, "saved"), "new!".toByteArray()) })
        assertEquals(setOf("new!"), foundOnceReturned { root, files -> files.replace(File(root, "saved"), "new!".toByteArray()) })
    }

    @Test fun writingInPlaceCanLoseBoth() {
        assertEquals(
            setOf("old!", "", "ne", "\u0000".repeat(4), "new!"),
            found { root, files -> files.writeAndSync(File(root, "saved"), "new!".toByteArray()) },
        )
    }

    @Test fun aNameThatWasNotSyncedCanGoBack() {
        val renamed: (File, DurableFiles) -> Unit = { root, files ->
            files.writeAndSync(File(root, "staged"), "new!".toByteArray())
            files.atomicRename(File(root, "staged"), File(root, "saved"))
        }
        assertEquals(setOf("old!", "new!"), foundOnceReturned(renamed))
    }

    @Test fun aDeletedFileCanComeBackUntilItsDirectoryIsSynced() {
        assertEquals(setOf("old!", null), foundOnceReturned { root, files -> files.delete(File(root, "saved")) })
        assertEquals(setOf<String?>(null), foundOnceReturned { root, files -> files.delete(File(root, "saved")); files.syncDirectory(root) })
    }

    @Test fun everyRefusedStepOfAReplacementKeepsAWholeFile() {
        val outcomes = mutableSetOf<Pair<Boolean, String>>()
        PowerCut(old) { root, files -> files.replace(File(root, "saved"), "new!".toByteArray()) }
            .whenEveryStepIsRefused { outcomes += it.returned!!.isSuccess to File(it.root, "saved").readText() }
        // The last refusal is the directory sync: the new file is in place, but was not promised.
        assertEquals(setOf(false to "old!", false to "new!"), outcomes)
    }

    @Test fun aWriteBehindItsBackFailsTheTest() {
        val failure = assertThrows(AssertionError::class.java) {
            PowerCut { root, _ -> File(root, "saved").writeText("new!") }.afterEveryStep { }
        }
        assertTrue(failure.message!!.contains("outside DurableFiles"))
    }
}
