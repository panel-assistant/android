package io.panelassistant.android.platform

import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.test.mock.MockPackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe

/** Drives the monitor the way the service does: a stored record, a read, and the checks it runs. */
class VendorSoftwareMonitorTest {
    private class MemoryStore(var raw: String? = null) : VendorSoftwareStore {
        var saves = 0
        /** Number of upcoming saves that fail, leaving [raw] unchanged as the durable store does. */
        var failNext = 0
        override fun load(): String? = raw
        override fun save(encoded: String): Boolean {
            if (failNext > 0) {
                failNext--
                return false
            }
            saves++
            raw = encoded
            return true
        }
    }

    private val x2iFingerprint = "Shelly/Jenna/Jenna:11/RD2A.211001.002/vJenna.9a5979d:user/release-keys"
    private fun stargate(code: Long, name: String) =
        VendorApp("cloud.shelly.stargate", VendorApp.ROLE_DEVICE_OWNER, name, code, 1_761_268_074_000)
    private val x2i284 = VendorIdentity(x2iFingerprint, stargate(261019446, "2.8.4-f71b1f4f8"))
    private val x2i285 = VendorIdentity(x2iFingerprint, stargate(261100000, "2.8.5-test"))
    private val tpa10 = VendorIdentity("tuya/tpa10/tpa10:11/RD2A.211001.002/2.6.8-beta.33:userdebug/release-keys", null)
    private val tpa10Next = tpa10.copy(fingerprint = "tuya/tpa10/tpa10:11/RD2A.211001.002/2.6.9:userdebug/release-keys")

    private class Harness(store: MemoryStore, var current: VendorIdentity?, var now: Long = 1_000) {
        val logs = mutableListOf<String>()
        var checkRuns = 0
        var checkResult: () -> Map<String, String> = { mapOf("home" to "ok", "admin" to "ok", "profile" to "x") }
        val monitor = VendorSoftwareMonitor(
            store = store,
            read = { current },
            checks = { checkRuns++; checkResult() },
            now = { now },
            log = { logs += it },
        )
    }

    @Test fun firstReadRecordsABaselineWithNoTransitionAndNoChecks() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        val state = h.monitor.observe()!!
        assertEquals(x2i284, state.baseline)
        assertTrue(state.transitions.isEmpty())
        assertEquals(0, h.checkRuns)
        assertEquals(1, h.logs.count { it.startsWith("vendor baseline recorded") })
        assertTrue(h.logs.none { it.contains("changed") })
    }

    @Test fun anIdenticalReadWritesAndLogsNothing() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        val saves = store.saves
        val logs = h.logs.size
        h.now = 2_000
        h.monitor.observe()
        assertEquals(saves, store.saves)
        assertEquals(logs, h.logs.size)
        assertEquals(0, h.checkRuns)
    }

    @Test fun aVendorAppUpdateWithTheSameFingerprintIsOneTransitionThenChecks() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        h.current = x2i285
        h.now = 5_000
        val state = h.monitor.observe()!!
        assertEquals(x2i285, state.baseline)
        val t = state.transitions.single()
        assertEquals(x2i284, t.from)
        assertEquals(x2i285, t.to)
        assertEquals(mapOf("home" to "ok", "admin" to "ok", "profile" to "x"), t.checks)
        assertEquals(1, h.checkRuns)
        val changed = h.logs.single { it.startsWith("vendor software changed") }
        assertTrue(changed, changed.contains("261019446") && changed.contains("261100000"))
        assertTrue(changed, !changed.contains("fingerprint"))
        // Survives a restart of the process: a new monitor over the same store sees no new change.
        val again = Harness(store, x2i285)
        again.monitor.observe()
        assertEquals(0, again.checkRuns)
        assertTrue(again.logs.isEmpty())
        assertEquals(1, VendorSoftwareLedger.decode(store.raw)!!.transitions.size)
    }

    @Test fun aSystemUpdateOnAPanelWithNoVendorAppIsATransition() {
        val store = MemoryStore()
        val h = Harness(store, tpa10)
        h.monitor.observe()
        h.current = tpa10Next
        val t = h.monitor.observe()!!.transitions.single()
        assertTrue(t.describe(), t.describe().startsWith("fingerprint "))
        assertEquals(1, h.checkRuns)
    }

    @Test fun onlyTheVersionNameOrUpdateTimeChangingIsNotAChange() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        h.current = x2i284.copy(app = x2i284.app!!.copy(versionName = "renamed", updatedAtMs = 9))
        assertTrue(h.monitor.observe()!!.transitions.isEmpty())
    }

    @Test fun theVendorAppDisappearingOrAppearingIsAChange() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        h.current = x2i284.copy(app = null)
        assertNull(h.monitor.observe()!!.transitions.last().to.app)
        h.current = x2i284
        assertNotNull(h.monitor.observe()!!.transitions.last().to.app)
        assertEquals(2, h.checkRuns)
    }

    @Test fun checksInterruptedAfterTheTransitionRunOnceAtTheNextObserveWithoutASecondTransition() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        h.current = x2i285
        h.checkResult = { throw IllegalStateException("process killed") }
        // The crash is modelled by a store that holds the transition but not its results.
        val committed = VendorSoftwareLedger.observe(VendorSoftwareLedger.decode(store.raw), x2i285, 7_000)
            as VendorSoftwareLedger.Outcome.Changed
        store.raw = VendorSoftwareLedger.encode(committed.state)
        val restarted = Harness(store, x2i285)
        val state = restarted.monitor.observe()!!
        assertEquals(1, state.transitions.size)
        assertEquals(1, restarted.checkRuns)
        assertNotNull(state.transitions.single().checks)
        assertTrue(restarted.logs.none { it.startsWith("vendor software changed") })
        // And never again.
        Harness(store, x2i285).also { it.monitor.observe(); assertEquals(0, it.checkRuns) }
    }

    @Test fun aFailingCheckIsRecordedAsFailedAndStillClosesTheTransition() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        h.current = x2i285
        h.checkResult = { throw IllegalStateException("boom") }
        val t = h.monitor.observe()!!.transitions.single()
        assertEquals("failed: IllegalStateException", t.checks!!["checks"])
        h.checkResult = { mapOf("home" to "ok") }
        h.monitor.observe()
        // A recorded failure is a result: the next observe does not rerun the checks.
        assertEquals(1, h.checkRuns)
    }

    @Test fun anUnreadableIdentityChangesNothing() {
        val store = MemoryStore()
        val h = Harness(store, null)
        assertNull(h.monitor.observe())
        assertNull(store.raw)
    }

    @Test fun failedActiveAdminQueryKeepsTheBaseline() = assertFailedAndroidRead {
        activeAdmins = { throw SecurityException("active admins unavailable") }
    }

    @Test fun failedReceiverQueryKeepsTheBaseline() = assertFailedAndroidRead {
        packages.receivers = { throw IllegalStateException("receiver roster unavailable") }
    }

    @Test fun failedOwnerQueryKeepsTheBaseline() = assertFailedAndroidRead {
        owner = { throw SecurityException("device owner unavailable") }
    }

    @Test fun failedFallbackLauncherQueryKeepsTheBaseline() = assertFailedAndroidRead(hasOwner = false) {
        val available = packages.info
        packages.info = { pkg ->
            if (pkg == VENDOR_HOME) throw IllegalStateException("package info unavailable")
            available(pkg)
        }
    }

    @Test fun missingPackageInfoForAnIdentifiedOwnerKeepsTheBaseline() = assertFailedAndroidRead {
        packages.info = { throw PackageManager.NameNotFoundException(it) }
    }

    @Test fun absentLauncherFallsBackAndGenuineRemovalIsRecorded() {
        val android = AndroidQueries(hasOwner = false)
        val installed = android.packages.info
        android.packages.info = { pkg ->
            if (pkg == VENDOR_HOME) throw PackageManager.NameNotFoundException(pkg)
            installed(pkg)
        }
        val first = android.monitor.observe()!!
        assertEquals(ALTERNATE_HOME, first.baseline.app?.packageName)
        assertEquals(VendorApp.ROLE_VENDOR_HOME, first.baseline.app?.role)

        android.packages.info = { throw PackageManager.NameNotFoundException(it) }
        val removed = android.monitor.observe()!!
        assertNull(removed.baseline.app)
        assertEquals(first.baseline, removed.transitions.single().from)
        assertEquals(1, android.checkRuns)
    }

    private fun assertFailedAndroidRead(hasOwner: Boolean = true, fail: AndroidQueries.() -> Unit) {
        val android = AndroidQueries(hasOwner)
        val first = android.monitor.observe()!!
        assertEquals(if (hasOwner) OWNER else VENDOR_HOME, first.baseline.app?.packageName)
        assertEquals(if (hasOwner) VendorApp.ROLE_DEVICE_OWNER else VendorApp.ROLE_VENDOR_HOME, first.baseline.app?.role)
        val saved = android.store.raw
        val logs = android.logs.toList()

        android.fail()
        assertNull(android.monitor.observe())
        assertEquals(saved, android.store.raw)
        assertEquals(1, android.store.saves)
        assertEquals(0, android.checkRuns)
        assertEquals(logs, android.logs)
        assertEquals(first, VendorSoftwareMonitor.latest())
    }

    private class AndroidQueries(hasOwner: Boolean) {
        val store = MemoryStore()
        val logs = mutableListOf<String>()
        var checkRuns = 0
        var activeAdmins: () -> Collection<String> = { listOf(OWN_PACKAGE) }
        var owner: (String) -> Boolean = { hasOwner && it == OWNER }
        // The host SDK's MockPackageManager constructor throws. Exercise its query overrides only.
        val packages = (unsafe.allocateInstance(QueryPackages::class.java) as QueryPackages).apply {
            receivers = {
                listOf(ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = OWNER } })
            }
            info = { pkg -> PackageInfo().apply { packageName = pkg; versionCode = 1 } }
        }
        val monitor = VendorSoftwareMonitor(
            store = store,
            read = {
                VendorSoftwareMonitor.readIdentity(
                    packages, "fingerprint", OWN_PACKAGE, listOf(VENDOR_HOME, ALTERNATE_HOME), activeAdmins, owner,
                )
            },
            checks = { checkRuns++; mapOf("home" to "ok") },
            log = { logs += it },
        )
    }

    private class QueryPackages : MockPackageManager() {
        lateinit var receivers: () -> List<ResolveInfo>
        lateinit var info: (String) -> PackageInfo

        override fun queryBroadcastReceivers(intent: Intent, flags: Int): List<ResolveInfo> = receivers()
        override fun getPackageInfo(packageName: String, flags: Int): PackageInfo = info(packageName)
    }

    private companion object {
        const val OWN_PACKAGE = "panel.assistant"
        const val OWNER = "vendor.owner"
        const val VENDOR_HOME = "vendor.home"
        const val ALTERNATE_HOME = "vendor.alternate"
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as Unsafe
    }

    @Test fun onlyTheLatestTransitionsAreKept() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        repeat(VendorSoftwareLedger.MAX_TRANSITIONS + 3) { i ->
            h.current = VendorIdentity(x2iFingerprint, stargate(261019447L + i, "v$i"))
            h.monitor.observe()
        }
        val state = VendorSoftwareLedger.decode(store.raw)!!
        assertEquals(VendorSoftwareLedger.MAX_TRANSITIONS, state.transitions.size)
        assertEquals(state.baseline, state.transitions.last().to)
    }

    @Test fun anUnreadableStoredRecordStartsAFreshBaseline() {
        val store = MemoryStore("{not json")
        val h = Harness(store, x2i284)
        assertTrue(h.monitor.observe()!!.transitions.isEmpty())
        assertEquals(0, h.checkRuns)
    }

    @Test fun anUnsavedTransitionIsNotLoggedCheckedOrPublishedAndTheNextObserveRecordsIt() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        val first = h.monitor.observe()!!
        h.current = x2i285
        store.failNext = 1
        assertNull(h.monitor.observe())
        assertEquals(0, h.checkRuns)
        assertTrue(h.logs.none { it.startsWith("vendor software changed") })
        assertEquals(first, VendorSoftwareMonitor.latest())
        assertEquals(x2i284, VendorSoftwareLedger.decode(store.raw)!!.baseline)
        // Retried: exactly one transition, then its checks.
        val state = h.monitor.observe()!!
        assertEquals(1, state.transitions.size)
        assertEquals(1, h.checkRuns)
        assertEquals(1, h.logs.count { it.startsWith("vendor software changed") })
    }

    @Test fun anUnsavedFirstBaselineIsRecordedByTheNextObserve() {
        val store = MemoryStore().apply { failNext = 1 }
        val h = Harness(store, x2i284)
        assertNull(h.monitor.observe())
        assertNull(store.raw)
        assertTrue(h.monitor.observe()!!.transitions.isEmpty())
        assertEquals(1, h.logs.count { it.startsWith("vendor baseline recorded") })
    }

    @Test fun unsavedCheckResultsLeaveTheTransitionPendingAndTheChecksRunAgain() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        // The transition is durable (as after a crash before its checks); then the results' save fails.
        val committed = VendorSoftwareLedger.observe(VendorSoftwareLedger.decode(store.raw), x2i285, 9)
            as VendorSoftwareLedger.Outcome.Changed
        store.raw = VendorSoftwareLedger.encode(committed.state)
        h.current = x2i285
        store.failNext = 1
        val pending = h.monitor.observe()!!
        assertNull(pending.transitions.single().checks)
        assertNull(VendorSoftwareLedger.decode(store.raw)!!.pendingChecks?.checks)
        assertEquals(1, h.checkRuns)
        val done = h.monitor.observe()!!
        assertEquals(2, h.checkRuns)
        assertNotNull(done.transitions.single().checks)
        assertNotNull(VendorSoftwareLedger.decode(store.raw)!!.transitions.single().checks)
    }

    @Test fun publicLogsRedactWatchedPackagesWhileTheStoreKeepsRawMetadata() {
        val retiredPackage = "com.private.retired"
        val previousPackage = "com.private.previous"
        val currentPackage = "com.private.current"
        val retired = VendorIdentity(x2iFingerprint, VendorApp(retiredPackage, VendorApp.ROLE_VENDOR_HOME, "3.0", 30, null))
        val previous = retired.copy(app = VendorApp(previousPackage, VendorApp.ROLE_VENDOR_HOME, "3.1", 31, null))
        val current = previous.copy(app = VendorApp(currentPackage, VendorApp.ROLE_DEVICE_OWNER, "3.2 $retiredPackage", 32, null))
        val store = MemoryStore()
        val h = Harness(store, retired)
        h.monitor.observe()
        h.current = previous
        h.checkResult = { mapOf("profile" to "normal-profile") }
        h.monitor.observe()
        h.current = current
        h.checkResult = { mapOf("home" to "ok", "profile" to previousPackage) }
        h.monitor.observe()

        val log = h.logs.joinToString("\n")
        for (packageName in listOf(retiredPackage, previousPackage, currentPackage)) {
            assertFalse("Monitor log disclosed $packageName: $log", log.contains(packageName))
        }
        assertTrue(log, log.contains("vendor_home 3.0 (30)"))
        assertTrue(log, log.contains("vendor_home 3.1 (31) -> device_owner ? (32) (another package)"))
        assertTrue(log, log.contains("profile=normal-profile"))
        assertTrue(log, log.contains("home=ok"))
        val saved = checkNotNull(VendorSoftwareLedger.decode(store.raw))
        assertEquals(current, saved.baseline)
        assertEquals(retired, saved.transitions.first().from)
        assertEquals(previous, saved.transitions.last().from)
        assertEquals(mapOf("home" to "ok", "profile" to previousPackage), saved.transitions.last().checks)
    }

    @Test fun aChangeOverTakingUncheckedWorkSettlesItAsSupersededAndChecksOnlyTheNewOne() {
        val store = MemoryStore()
        val h = Harness(store, x2i284)
        h.monitor.observe()
        // A -> B is durable but its checks never ran (the process stopped first).
        val ab = VendorSoftwareLedger.observe(VendorSoftwareLedger.decode(store.raw), x2i285, 7)
            as VendorSoftwareLedger.Outcome.Changed
        store.raw = VendorSoftwareLedger.encode(ab.state)
        val x2i286 = VendorIdentity(x2iFingerprint, stargate(261200000, "2.8.6-test"))
        h.current = x2i286
        val state = h.monitor.observe()!!
        assertEquals(2, state.transitions.size)
        assertEquals(VendorSoftwareLedger.SUPERSEDED, state.transitions[0].checks)
        assertEquals(mapOf("home" to "ok", "admin" to "ok", "profile" to "x"), state.transitions[1].checks)
        assertNull(state.pendingChecks)
        assertEquals(1, h.checkRuns)
        // Durable, and nothing is left pending for a later observe.
        Harness(store, x2i286).also { it.monitor.observe(); assertEquals(0, it.checkRuns) }
        assertTrue(VendorSoftwareLedger.decode(store.raw)!!.transitions.all { it.checks != null })
    }
}
