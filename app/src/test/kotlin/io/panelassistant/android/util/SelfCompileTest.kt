package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SelfCompileTest {
    @get:Rule val folder = TemporaryFolder()

    private var installed = 1_000L
    private var quiet = true
    private var data: Pair<Long, Long>? = 2_000L.mib to 3_500L.mib
    private var routed = true
    private var compiles = 0
    private val record by lazy { File(folder.root, "self-compile") }

    private val Long.mib get() = this shl 20

    /** A new instance per check, as after a process restart: only the stored record carries over. */
    private fun check(store: File = record) =
        SelfCompile(store, { installed }, { quiet }, { data }, { if (routed) ({ compiles++ }) else null }).check()

    @Test fun compilesOncePerInstalledUpdate() {
        repeat(3) { check() }
        assertEquals(1, compiles)
        installed = 2_000L
        repeat(3) { check() }
        assertEquals(2, compiles)
    }

    @Test fun waitsForAQuietMomentWithoutSpendingTheAttempt() {
        quiet = false
        check()
        assertEquals(0, compiles)
        quiet = true
        check()
        assertEquals(1, compiles)
    }

    @Test fun leavesAndroidsLowStorageReserveAndRoomToWork() {
        // 3,500 MiB of /data: a 350 MiB reserve plus 100 MiB to work in. The reserve stops at 500 MiB.
        for (short in listOf(449L.mib to 3_500L.mib, 599L.mib to 64_000L.mib, null)) {
            data = short
            check()
        }
        assertEquals(0, compiles)
        data = 450L.mib to 3_500L.mib
        check()
        assertEquals(1, compiles)
    }

    @Test fun aPanelWithNoRootRouteKeepsItsAttempt() {
        routed = false
        repeat(2) { check() }
        assertEquals(false, record.exists())
        routed = true
        repeat(2) { check() }
        assertEquals(1, compiles)
    }

    @Test fun anAttemptThatCannotBeRecordedIsNotMade() {
        check(File(folder.root, "missing/self-compile"))
        assertEquals(0, compiles)
    }

    @Test fun anUnreadableInstallTimeCompilesNothing() {
        installed = 0L
        check()
        assertEquals(0, compiles)
    }
}
