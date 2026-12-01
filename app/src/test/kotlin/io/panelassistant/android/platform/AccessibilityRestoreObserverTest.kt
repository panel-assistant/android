package io.panelassistant.android.platform

import io.panelassistant.android.AppIdentity
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.platform.PanelPermissionRepair.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The observer as the running service drives it: Android's enabled list changes, the observer's
 * delayed check runs, and the real restore writes the list. Only the settings store, the scheduler,
 * the helper and su are stand-ins.
 */
class AccessibilityRestoreObserverTest {
    private val ours = "${AppIdentity.OWN}/${AppIdentity.CODE_PACKAGE}.input.PanelAccessibilityService"
    private val other = "com.vendor/.Reader"

    /** Android's secure setting plus the app's three write routes. */
    private inner class Panel(
        var services: String?,
        var ownGrant: Boolean = true,
        helperReply: DaemonLongResult = DaemonLongResult.NotSubmitted,
        rootAvailable: Boolean = false,
    ) {
        val writes = mutableListOf<String>()
        val helperSent = mutableListOf<String>()
        val tasks = mutableListOf<Pair<Long, () -> Unit>>()
        var stopping = false
        var duringHelper: () -> Unit = {}
        var duringSuProbe: () -> Unit = {}
        var duringOwnRead: () -> Unit = {}
        var duringHandshake: () -> Unit = {}
        var duringListedRead: () -> Unit = {}
        /** A dispatched check cannot be withdrawn: cancel then only marks it, as a running coroutine. */
        var cancelRemovesTask = true
        val root = FakeRootShell(
            outputs = mapOf("settings get secure enabled_accessibility_services" to "${services ?: "null"}\n"),
            available = rootAvailable,
            onRun = { cmd ->
                if (cmd.startsWith("settings put secure enabled_accessibility_services ")) {
                    write(cmd.removePrefix("settings put secure enabled_accessibility_services "))
                }
            },
        )
        val helper = object : Daemon {
            override fun available() = helperReply != DaemonLongResult.NotSubmitted
            override fun send(cmd: String): String? = error("unexpected $cmd")
            override fun sendBytes(cmd: String): ByteArray? = error("unexpected $cmd")
            override fun sendLong(cmd: String, timeoutMs: Long): DaemonLongResult {
                helperSent += cmd
                duringHelper()
                if (helperReply != DaemonLongResult.NotSubmitted) write(listOfNotNull(services, ours).joinToString(":"))
                return helperReply
            }
            /** As HelperClient: the identity handshake runs first, then admission, then the command. */
            override fun sendLong(cmd: String, timeoutMs: Long, beforeSubmit: () -> Boolean): DaemonLongResult {
                duringHandshake()
                return if (beforeSubmit()) sendLong(cmd, timeoutMs) else DaemonLongResult.NotSubmitted
            }
        }
        val observer = AccessibilityRestoreObserver(
            listed = { PanelPermissionRepair.accessibilityHeld(AppIdentity.OWN, services, true) },
            restore = { admitted ->
                PanelPermissionRepair.restoreAccessibility(
                    AppIdentity.OWN,
                    listed = { duringListedRead(); PanelPermissionRepair.accessibilityHeld(AppIdentity.OWN, services, true) },
                    ownRead = if (ownGrant) { { duringOwnRead(); services } } else null,
                    ownPut = ::write,
                    helper = helper,
                    root = object : RootShell by root {
                        override fun available(): Boolean { duringSuProbe(); return root.available() }
                    },
                    admitted = admitted,
                )
            },
            schedule = { delay, check ->
                val task = delay to check
                tasks += task
                val cancel: () -> Unit = { if (cancelRemovesTask) tasks.remove(task) }
                cancel
            },
            isStopping = { stopping },
        )

        var duringWrite: () -> Unit = {}

        fun write(value: String): Boolean {
            duringWrite()
            writes += value
            services = value
            return true
        }

        /** Another writer changes the list; Android notifies the observer. */
        fun changeBy(value: String?) {
            services = value
            observer.onChange()
        }

        fun runDue() {
            val due = tasks.toList()
            tasks.clear()
            due.forEach { (delay, check) ->
                assertEquals(AccessibilityRestoreObserver.DELAY_MS, delay)
                check()
            }
        }
    }

    @Test fun aRemovalByAnotherWriterIsRestoredWithTheOtherEntriesKept() {
        val panel = Panel("$other:$ours")
        panel.changeBy(other)
        assertEquals("nothing written before the delay", 0, panel.writes.size)
        panel.runDue()
        assertEquals("$other:$ours", panel.services)
        assertEquals(1, panel.writes.size)
        // The restore's own write is a change too; its check finds the service listed and writes nothing.
        panel.observer.onChange()
        panel.runDue()
        assertEquals(1, panel.writes.size)
    }

    @Test fun aShortRemoveAndAddBySelfSettlesBeforeTheCheckAndWritesNothing() {
        val panel = Panel(ours)
        panel.changeBy("")
        panel.changeBy(ours)
        assertEquals("the later change replaces the pending check", 1, panel.tasks.size)
        panel.runDue()
        assertTrue(panel.writes.isEmpty())
    }

    @Test fun anotherAppsRemovalNeverRemovesOrAddsAnythingElse() {
        val panel = Panel("$other:$ours")
        panel.changeBy(ours)
        panel.runDue()
        assertEquals(ours, panel.services)
        assertTrue(panel.writes.isEmpty())
    }

    @Test fun anUnsetListGetsTheComponentAlone() {
        val panel = Panel(ours)
        panel.changeBy(null)
        panel.runDue()
        assertEquals(ours, panel.services)
    }

    @Test fun withoutTheOwnGrantTheHelperThenSuRestoreIt() {
        val viaHelper = Panel(other, ownGrant = false, helperReply = DaemonLongResult.Reply("OK"))
        viaHelper.changeBy(other)
        viaHelper.runDue()
        assertEquals(listOf("GRANT ${AppIdentity.OWN} ACCESSIBILITY"), viaHelper.helperSent)
        assertEquals("$other:$ours", viaHelper.services)

        val viaSu = Panel(other, ownGrant = false, rootAvailable = true)
        viaSu.changeBy(other)
        viaSu.runDue()
        assertEquals("$other:$ours", viaSu.services)
        assertTrue(viaSu.root.ran.contains("settings put secure accessibility_enabled 1"))
    }

    @Test fun noRouteLeavesTheListAsItWasAndReportsNoHelper() {
        val panel = Panel(other, ownGrant = false)
        assertEquals(Outcome.NO_HELPER, PanelPermissionRepair.restoreAccessibility(
            AppIdentity.OWN, { PanelPermissionRepair.accessibilityHeld(AppIdentity.OWN, panel.services, true) },
            null, { true }, panel.helper, panel.root, admitted = { true },
        ))
        assertEquals(other, panel.services)
        assertTrue(panel.writes.isEmpty())
    }

    @Test fun nothingRunsWhileStoppingOrAfterClose() {
        val stopping = Panel(ours)
        stopping.stopping = true
        stopping.changeBy(other)
        assertTrue(stopping.tasks.isEmpty())

        val closed = Panel(ours)
        closed.changeBy(other)
        closed.observer.close()
        assertTrue("close cancels the pending check", closed.tasks.isEmpty())
        closed.changeBy(other)
        assertTrue(closed.tasks.isEmpty())
        assertEquals(other, closed.services)
    }

    @Test fun aCheckAlreadyDispatchedWhenReplacedNeitherWritesNorClearsItsReplacement() {
        val panel = Panel(ours)
        panel.cancelRemovesTask = false
        panel.changeBy(other)
        panel.changeBy(other)
        val (stale, replacement) = panel.tasks.toList()
        stale.second()
        assertTrue("the stale check writes nothing", panel.writes.isEmpty())
        panel.observer.close()
        replacement.second()
        assertTrue("close still stops the replacement", panel.writes.isEmpty())
        assertEquals(other, panel.services)
    }

    @Test fun stoppingWhileTheHelperBlocksStartsNoSuWrite() {
        val panel = Panel(other, ownGrant = false, rootAvailable = true)
        panel.duringHelper = { panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertEquals(1, panel.helperSent.size)
        assertTrue(panel.root.ran.isEmpty())
        assertEquals(other, panel.services)
    }

    @Test fun closingBeforeOrDuringRegistrationLeavesNothingRegistered() {
        var stopping = false
        val closedEarly = AccessibilityRestoreRegistration { stopping }
        closedEarly.close()
        var registered = 0
        closedEarly.open { registered++; AutoCloseable {} }
        assertEquals("a close before open registers nothing", 0, registered)

        var released = 0
        val racing = AccessibilityRestoreRegistration { stopping }
        racing.open {
            stopping = true // teardown marks the service stopping before its close runs
            AutoCloseable { released++ }
        }
        assertEquals("the late registration is closed", 1, released)
        racing.close()
        assertEquals(1, released)
    }

    @Test fun stoppingDuringTheSuProbeStartsNoSecureSettingsWrite() {
        val panel = Panel(other, ownGrant = false, rootAvailable = true)
        panel.duringSuProbe = { panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertTrue("no su write after teardown began", panel.root.ran.isEmpty())
        assertEquals(other, panel.services)
    }

    @Test fun stoppingDuringTheSuListWriteSkipsTheEnableWrite() {
        val panel = Panel(other, ownGrant = false, rootAvailable = true)
        panel.duringWrite = { panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertEquals(listOf("settings put secure enabled_accessibility_services $other:$ours"), panel.root.ran)
    }

    @Test fun stoppingDuringTheOwnListReadIssuesNoPut() {
        val panel = Panel(other)
        panel.duringOwnRead = { panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertTrue(panel.writes.isEmpty())
        assertEquals(other, panel.services)
    }

    @Test fun stoppingDuringTheReadBeforeTheHelperSubmitsNothing() {
        val panel = Panel(other, ownGrant = false, helperReply = DaemonLongResult.Reply("OK"))
        var reads = 0
        // The first read is the restore's own "is it missing?" check; stop during the one before the helper.
        panel.duringListedRead = { if (++reads == 2) panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertTrue(panel.helperSent.isEmpty())
        assertEquals(other, panel.services)
    }

    @Test fun stoppingDuringTheHelperHandshakeSendsNoGrant() {
        val panel = Panel(other, ownGrant = false, helperReply = DaemonLongResult.Reply("OK"))
        panel.duringHandshake = { panel.stopping = true }
        panel.changeBy(other)
        panel.runDue()
        assertTrue(panel.helperSent.isEmpty())
        assertEquals(other, panel.services)
    }
}
