package io.panelassistant.android.platform

import io.panelassistant.android.persistence.SqliteStatePreferences
import io.panelassistant.android.persistence.StateMutation
import io.panelassistant.android.persistence.StateNamespacePersistence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/** The production store over the real AppState preferences, with only the disk write made to fail. */
class VendorSoftwareStoreTest {
    private class SwitchablePersistence : StateNamespacePersistence {
        var failing = false
        override fun initialize(): Map<String, Any> = emptyMap()
        override fun persist(mutation: StateMutation): Boolean = !failing
        override fun replace(snapshot: Map<String, Any>): Boolean = !failing
    }

    private val fp = "Shelly/Jenna/Jenna:11/RD2A.211001.002/vJenna.9a5979d:user/release-keys"
    private fun stargate(code: Long) = VendorIdentity(fp, VendorApp("cloud.shelly.stargate", "device_owner", "v$code", code, null))

    @Test fun aFailedDiskWriteIsNotTakenForADurableTransitionAndIsRetried() {
        val disk = SwitchablePersistence()
        val writer = Executors.newSingleThreadExecutor()
        try {
            val store = AndroidVendorSoftwareStore(SqliteStatePreferences(disk, writer))
            var current = stargate(1)
            var checkRuns = 0
            val logs = mutableListOf<String>()
            val monitor = VendorSoftwareMonitor(store, { current }, { checkRuns++; mapOf("home" to "ok") }, { 1 }, { logs += it })
            monitor.observe()
            current = stargate(2)
            disk.failing = true
            assertNull(monitor.observe())
            assertEquals(0, checkRuns)
            assertEquals(1L, VendorSoftwareLedger.decode(store.load())!!.baseline.app!!.versionCode)
            disk.failing = false
            val state = monitor.observe()!!
            assertEquals(1, state.transitions.size)
            assertEquals(1, checkRuns)
            assertEquals(1, logs.count { it.startsWith("vendor software changed") })
            assertTrue(VendorSoftwareLedger.decode(store.load())!!.transitions.single().checks != null)
        } finally {
            writer.shutdownNow()
        }
    }
}
