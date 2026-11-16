package io.panelassistant.android

import android.content.SharedPreferences
import io.panelassistant.android.control.*
import io.panelassistant.android.metrics.PanelMetrics
import io.panelassistant.android.testsupport.scratchDirectory
import io.panelassistant.android.util.ZigbeeReadFixture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

/** Existing service/controller/transport APIs keep this caller proof compilable on the old base. */
class AdbHelperReadBehaviorTest {
    @Test fun externalAdbObservationUsesHelperEvenWhenDirectSuIsUnavailable() = withObservation(false, "PROPS=1 LISTEN=0\n") { active, wire ->
        assertEquals(true, active)
        assertEquals(1, wire.bytes.size)
    }

    @Test fun persistedAdbReportsListenerRatherThanItsOwnEnabledProperties() = withObservation(true, "PROPS=1 LISTEN=0\n") { active, wire ->
        assertEquals(false, active)
        assertEquals(1, wire.bytes.size)
    }

    @Test fun missingAndUnknownHelperRemainUnknownInsteadOfOff() {
        for (reply in listOf(null, "ERR\n", "PROPS=? LISTEN=?\n")) withObservation(false, reply) { active, _ -> assertNull(active) }
    }

    /** The management refresh runs about once a minute on a panel without root; each refresh used to start
     *  a getprop child per property and a cat child per socket table. */
    @Test fun appReadsAdbPropertiesWithoutStartingAProcess() {
        val reads = AppReads(properties = mapOf("service.adb.tcp.port" to "5555"))
        withObservation(false, null, reads = reads) { active, wire ->
            assertEquals(true, active)
            assertTrue(wire.bytes.isEmpty())
        }
        withObservation(false, null, reads = reads) { _, _ -> }
        assertEquals("a repeated refresh starts no process", emptyList<List<String>>(), reads.startsAfterFirst())
    }

    @Test fun persistedAdbReadsTheSocketTablesWithoutStartingAProcess() {
        val listening = AppReads(tables = mapOf("/proc/net/tcp" to tcpTable("00000000:15B3 0A"), "/proc/net/tcp6" to tcpTable()))
        withObservation(true, null, reads = listening) { active, wire ->
            assertEquals(true, active)
            assertTrue(wire.bytes.isEmpty())
        }
        val closed = AppReads(tables = mapOf("/proc/net/tcp" to tcpTable("00000000:15B3 01"), "/proc/net/tcp6" to tcpTable()))
        withObservation(true, null, reads = closed) { active, wire ->
            assertEquals(false, active)
            assertTrue(wire.bytes.isEmpty())
        }
        withObservation(true, null, reads = closed) { _, _ -> }
        assertEquals("a repeated refresh starts no process", emptyList<List<String>>(), closed.startsAfterFirst())
    }

    /** In-process sources for the app's own ADB reads. Only the candidate has the seam; on the base the
     *  injection finds nothing and the old child-process readers run, which cannot launch on this host. */
    private class AppReads(
        val properties: Map<String, String> = emptyMap(),
        val tables: Map<String, String> = emptyMap(),
    ) {
        val starts = mutableListOf<List<String>>()
        private var firstObservationStarts: Int? = null
        fun markFirstObservation() { if (firstObservationStarts == null) firstObservationStarts = starts.size }
        fun startsAfterFirst(): List<List<String>> = starts.drop(firstObservationStarts ?: 0)
    }

    private fun tcpTable(vararg rows: String): String = buildString {
        append("  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n")
        rows.forEachIndexed { index, row ->
            val (local, state) = row.split(" ")
            append("   $index: $local 00000000:0000 $state 00000000:00000000 00:00000000 00000000  2000        0 1 1 0000000000000000 100 0 0 10 0\n")
        }
    }

    private fun <T> withAppReads(reads: AppReads?, action: () -> T): T {
        val seam = runCatching { Class.forName("io.panelassistant.android.control.NetworkAdbAppReads") }.getOrNull()
        if (reads == null || seam == null) return action()
        val instance = seam.getField("INSTANCE").get(null)
        fun field(name: String) = seam.getDeclaredField(name).apply { isAccessible = true }
        val saved = listOf("property", "openTable", "commands").associateWith { field(it).get(instance) }
        try {
            field("property").set(instance, { name: String -> reads.properties[name].orEmpty() })
            field("openTable").set(instance, { path: String ->
                java.io.ByteArrayInputStream((reads.tables[path] ?: throw java.io.FileNotFoundException(path)).toByteArray())
            })
            field("commands").set(instance, DirectAppCommands(processStarter = { argv ->
                synchronized(reads.starts) { reads.starts += argv }
                throw java.io.IOException("no process may start here")
            }))
            return action()
        } finally {
            saved.forEach { (name, value) -> field(name).set(instance, value) }
        }
    }

    @Test fun managedObservationRemainsOffWithoutReadingHelper() = withObservation(false, "PROPS=1 LISTEN=1\n", managed = true) { active, wire ->
        assertEquals(false, active)
        assertTrue(wire.bytes.isEmpty())
    }

    private fun withObservation(persisted: Boolean, reply: String?, managed: Boolean = false, reads: AppReads? = AppReads(), check: (Any?, ZigbeeReadFixture) -> Unit) = withAppReads(reads) {
        val service = PaneldService()
        val directory = scratchDirectory("service-adb-observation").toFile()
        val previous = ManagedNetworkAdb.managed
        try {
            ManagedNetworkAdb.managed = managed
            val preferences = Proxy.newProxyInstance(SharedPreferences::class.java.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
                when (method.name) {
                    "contains" -> args!![0] == "network_adb"
                    "getBoolean" -> if (args!![0] == "network_adb") persisted else args[1]
                    "getString" -> args!![1]
                    else -> error("unexpected preference operation ${method.name}")
                }
            } as SharedPreferences
            val config = Config(preferences)
            val root = FakeRootShell(available = false, suLaunchable = false)
            val wire = ZigbeeReadFixture().apply {
                version = "HELPER version=1.10.0 proto=1.10"
                replies["ADBSTATE"] = reply?.toByteArray()
            }
            val adb = AdbController(config, NetworkAdbDisableTransitionMarker(directory.resolve("adb-off")), root)
            // Candidate injection uses its normal Daemon field; old code still executes its real reader.
            adb.javaClass.declaredFields.firstOrNull { it.name == "daemon" }?.apply { isAccessible = true }?.set(adb, wire.client)
            val profile = fakeProfile(appCanSu = false)
            val controls = PaneldService::class.java.getDeclaredField("controls").apply { isAccessible = true }.get(service) as ServiceSystemControls
            listOf("adb" to adb, "cpu" to CpuController(profile, root, FakeDaemon(), PanelMetrics(FakeMetricSource())), "zigbee" to ZigbeeController(profile, root, FakeDaemon()), "relay" to RelayController(profile, root)).forEach { (name, value) ->
                ServiceSystemControls::class.java.getDeclaredField(name).apply { isAccessible = true }.set(controls, value)
            }
            PaneldService::class.java.getDeclaredField("config").apply { isAccessible = true }.set(service, config)
            val observation = PaneldService::class.java.getDeclaredMethod("observeManagementControllers", PrivilegedRouteObservation::class.java).apply { isAccessible = true }
                .invoke(service, PrivilegedRouteObservation(false, true))
            reads?.markFirstObservation()
            val active = observation.javaClass.getDeclaredMethod("getNetworkAdbActive").apply { isAccessible = true }.invoke(observation)
            check(active, wire)
            assertTrue(root.ran.isEmpty()); assertTrue(root.outputRan.isEmpty()); assertTrue(root.isolatedOutputRan.isEmpty()); assertEquals(0, root.availabilityChecks)
        } finally {
            ManagedNetworkAdb.managed = previous
            (PaneldService::class.java.getDeclaredField("scope").apply { isAccessible = true }.get(service) as CoroutineScope).cancel()
            directory.deleteRecursively()
        }
    }
}
