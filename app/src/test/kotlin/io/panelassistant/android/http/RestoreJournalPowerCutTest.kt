package io.panelassistant.android.http

import io.panelassistant.android.testsupport.Interruption
import io.panelassistant.android.testsupport.PowerCut
import io.panelassistant.android.util.InstallProgress
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A restore the power cut short is reported at the next start, whichever step it reached. */
class RestoreJournalPowerCutTest {
    @After fun forgetTheInterruption() = finishAnyRestore()

    private fun finishAnyRestore() =
        InstallProgress.finish(requireNotNull(InstallProgress.start("Restore")), "test cleanup", clearsInterruptedRestore = true)

    /** What the next start tells the owner: null when it reports no interrupted restore. */
    private fun reported(start: Interruption<*>): String? = try {
        if (RestoreJournal { start.root }.reportInterrupted()) InstallProgress.message else null
    } finally {
        finishAnyRestore()
    }

    private val started = "Restore interrupted before the configuration was saved; restore the backup again"
    private val saved = "Restore interrupted after the configuration was saved; restore the backup again"

    @Test fun aRestoreThatHoldsItsNoteIsReportedAfterAPowerCut() {
        val begin = PowerCut { root, files -> RestoreJournal(files) { root }.begin() }
        val found = mutableSetOf<String?>()
        begin.afterEveryStep {
            found += reported(it)
            if (it.returned != null) assertEquals(started, reported(it))
        }
        assertEquals(setOf(null, started), found)
        // Without a note the restore must not write anything, so it is told so, and then no restore is reported.
        begin.whenEveryStepIsRefused {
            assertEquals(if (it.returned!!.getOrThrow() == null) null else started, reported(it))
        }
    }

    /** The process that wrote the note may have ended before its name was synced. */
    @Test fun aRestoreThatFindsANoteKeepsIt() {
        val again = PowerCut { root, files ->
            files.writeAndSync(File(root, "staged"), "started".toByteArray())
            files.atomicRename(File(root, "staged"), File(root, "restore-in-progress"))
            RestoreJournal(files) { root }.begin()
        }
        again.afterEveryStep { if (it.returned != null) assertNotNull(reported(it)) }
        // A restore that is told to go on is certain to be reported.
        again.whenEveryStepIsRefused { if (it.returned?.getOrNull() != null) assertNotNull(reported(it)) }
    }

    @Test fun theNoteNamesTheOldStageOrTheNewOne() {
        val configSaved = PowerCut(prepare = ::begun) { root, files -> RestoreJournal(files) { root }.configSaved() }
        configSaved.afterEveryStep {
            val report = reported(it)
            assertTrue(report, report == started || report == saved)
            if (it.returned != null) assertEquals(saved, report)
        }
        configSaved.whenEveryStepIsRefused { assertTrue(reported(it) in setOf(started, saved)) }
    }

    @Test fun aFinishedRestoreIsNotReportedAfterAPowerCut() {
        val end = PowerCut(prepare = ::begun) { root, files -> RestoreJournal(files) { root }.end() }
        end.afterEveryStep { if (it.returned != null) assertNull(reported(it)) else reported(it) }
        end.whenEveryStepIsRefused { if (it.returned!!.getOrThrow()) assertNull(reported(it)) }
    }

    private fun begun(root: File) {
        assertNotNull(RestoreJournal { root }.begin())
    }
}
