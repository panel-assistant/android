package io.panelassistant.android.http

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.testing.testApplication
import io.panelassistant.android.Config
import io.panelassistant.android.config.Capabilities
import io.panelassistant.android.control.AdbController
import io.panelassistant.android.control.FakeRootShell
import io.panelassistant.android.control.ManagedNetworkAdb
import io.panelassistant.android.control.NetworkAdbDisableTransitionMarker
import io.panelassistant.android.control.SERVICE_ADB_TCP_PORT_PROPERTY
import io.panelassistant.android.control.observeNetworkAdbActiveState
import io.panelassistant.android.testsupport.TestSources
import io.panelassistant.android.testsupport.scratchDirectory
import org.json.JSONObject
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What the two Configure reads say about ADB across an ownership change, before and after the management
 * snapshot behind them refreshes. The full read (`GET /config`, the page's first read) and the half-second values
 * read (`GET /config/values`) each answer from one moment: the Network ADB value, whether the lease holds ADB and
 * whether ADB is open without this app are never taken from different moments, so neither read shows an ON switch
 * under a held lease, or names another opener for a listener this app now owns.
 *
 * The management snapshot is built the way PaneldService builds it (live `network_adb` from the controller,
 * `networkAdb` from the listener and the ownership it was seen under), refreshed on the IO dispatcher as in the
 * service; the clock is frozen, so only a refresh changes it.
 */
class NetworkAdbProjectionTransitionTest {
    @After fun releaseManagement() {
        ManagedNetworkAdb.managed = false
        ManagedNetworkAdb.recoveryHold = false
        ManagedNetworkAdb.owner = null
    }

    /** The panel as a management refresh would observe it now. */
    private class Panel(config: Config) {
        val adb = AdbController(config, NetworkAdbDisableTransitionMarker(
            java.io.File.createTempFile("adb-off", "", scratchDirectory("adb-off").toFile())))
        /** adbd listens on the network port, whoever opened it. */
        var listening = false
        /** Only the requested port is reported (`service.adb.tcp.port`), with no listener in the socket tables. */
        var portRequestedOnly = false
        fun projection(): ManagementProjection {
            val epoch = Config.networkAdbOwnershipEpoch.get()
            val managed = ManagedNetworkAdb.managed
            val persisted = adb.isPersisted(managed)
            val active = when {
                managed -> false
                // The service's own reader, over a property that asks for port 5555 and a socket table without it.
                portRequestedOnly -> observeNetworkAdbActiveState(
                    directPropertyRead = { name -> if (name == SERVICE_ADB_TCP_PORT_PROPERTY) "5555" else null },
                    directListenerRead = { "  sl  local_address rem_address   st tx_queue rx_queue\n" },
                    helperRead = { null },
                ) == true
                else -> listening
            }
            return ManagementProjection(
                emptyMap(), mapOf("network_adb" to persisted.toString()), Capabilities(appCanSu = true, networkAdb = true),
                emptyList(), wifiChronic = false,
                networkAdb = NetworkAdbObservation(persisted, managed, external = !persisted && active, epoch = epoch),
            )
        }
    }

    private var clock = 0L
    private lateinit var observations: ManagementObservations

    private fun install(fixture: PaneldServerHttpFixture, config: Config, panel: Panel) {
        observations = ManagementObservations(
            fixture.context,
            io.panelassistant.android.control.DensityController(canSu = false),
            { panel.projection() },
            { _, _ -> error("Unexpected diagnostics") },
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO),
            { false },
            nowMs = { clock },
            // su as the route server reports it (directSuReady), so the power-safety read asks no profile question.
            root = FakeRootShell(available = true, runResult = false),
            helperRootProbe = { false },
        )
        setField(fixture.server, "managementObservations", observations)
        setField(fixture.server, "configLiveValues", { mapOf("network_adb" to panel.adb.isPersisted().toString()) })
        observations.snapCache.get()
    }

    /** The ADB part of a Configure read, as the page reads it. */
    private data class Adb(
        val networkAdb: Boolean, val keepOff: Boolean, val managed: Boolean, val external: Boolean, val pending: String?,
        val ownerSwitch: String?, val hardened: Boolean,
    )

    private fun adb(body: JSONObject) = Adb(
        body.getJSONObject("settings").getBoolean("network_adb"),
        body.getJSONObject("settings").getBoolean("adb_keep_off"),
        body.getBoolean("network_adb_managed"),
        body.getBoolean("network_adb_external"),
        body.getJSONObject("apply_pending").optString("network_adb").ifEmpty { null },
        if (body.isNull("network_adb_owner_switch")) null else body.getString("network_adb_owner_switch"),
        body.getBoolean("hardened_mode"),
    )

    /** A state from the wire fixture the browser matrix renders (configure-adb-combinations.test.mjs). */
    private fun wire(id: String) = adb(
        JSONObject(TestSources.repoFile("tools/test/fixtures/adb-transition-wire.json").readText())
            .getJSONObject("states").getJSONObject(id),
    )

    private fun read(fixture: PaneldServerHttpFixture, path: String): Adb {
        var result: Adb? = null
        testApplication {
            application { fixture.mount(this) }
            result = adb(JSONObject(client.get(path).bodyAsText()))
        }
        return requireNotNull(result)
    }

    /** Both reads now: the full read and the values read. */
    private fun reads(fixture: PaneldServerHttpFixture) =
        read(fixture, "/api/v1/config") to read(fixture, "/api/v1/config/values")

    /** A refresh of the snapshot lands, as one would after its age runs out. */
    private fun refresh() {
        observations.snapCache.invalidate()
        observations.snapCache.get()
    }

    /** Waits until a snapshot observed under [persisted] (and from ownership period [epoch], when given) is published:
     *  the refresh a read started has landed. */
    private fun awaitObservationUnder(persisted: Boolean, epoch: Long? = null) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (observations.snapCache.peek()?.networkAdb?.persisted != persisted ||
            (epoch != null && observations.snapCache.peek()?.networkAdb?.epoch != epoch) ||
            observations.snapCache.ageMs() >= ManagementObservations.SNAP_TTL_MS) {
            check(System.nanoTime() < deadline) { "no refreshed snapshot was published" }
            Thread.sleep(10)
        }
    }

    @Test fun `at lease arm with an ON saved, both reads say ADB is held and Network ADB reads off`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            // A restore or import carried both on; ADB is open on Panel Assistant's own intent.
            config.setNetworkAdbEnabled(true); config.setAdbKeepOff(true)
            panel.listening = true
            install(fixture, config, panel)
            // The panel connects and the lease arms: ADB is held closed.
            ManagedNetworkAdb.managed = true
            val held = wire("held-at-arm")
            assertEquals(held to held, reads(fixture), "first reads at arm, before the snapshot refreshes")
            refresh()
            assertEquals(held to held, reads(fixture), "after the refresh")
        }

    @Test fun `Network ADB ON over an open listener reads as Panel Assistant's at once, not as another opener's`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            panel.listening = true
            install(fixture, config, panel)
            val opened = wire("off-over-open")
            assertEquals(opened to opened, reads(fixture), "another opener's listener before the press")
            // The owner's press: Panel Assistant takes the listener over (AdbController.set persists the intent).
            config.setNetworkAdbEnabled(true)
            val owned = wire("owner-on-over-open")
            assertEquals(owned to owned, reads(fixture), "right after the press, before the snapshot refreshes")
            refresh()
            assertEquals(owned to owned, reads(fixture), "after the refresh")
        }

    @Test fun `a queued ON over another opener's listener stays distinguishable from an ON Panel Assistant holds`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            panel.listening = true
            install(fixture, config, panel)
            setField(fixture.server, "pendingLiveSettings", { mapOf("network_adb" to "true") })
            val queued = wire("queued-on-over-open")
            assertEquals(queued to queued, reads(fixture))
            assertNotEquals(wire("owner-on-over-open"), queued)
        }

    @Test fun `Network ADB OFF over a listener another opener keeps names it once the snapshot refreshes`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            config.setNetworkAdbEnabled(true)
            panel.listening = true
            install(fixture, config, panel)
            val owned = wire("owner-on-over-open")
            assertEquals(owned to owned, reads(fixture))
            // OFF leaves ADB another opener started (completeNetworkAdbDisableTransition); the listener stays.
            config.setNetworkAdbEnabled(false)
            val unattributed = wire("off-over-open-unattributed")
            val opened = wire("off-over-open")
            assertEquals(unattributed, read(fixture, "/api/v1/config"),
                "a snapshot from before the OFF cannot say who keeps the listener open")
            // That read started the refresh itself, with the clock frozen: no wait for the snapshot's age to run out.
            awaitObservationUnder(persisted = false)
            assertEquals(opened to opened, reads(fixture), "once the refresh it started is published")
        }

    @Test fun `OFF, ON, OFF with the listener closed never revives the observation from before the ON`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            panel.listening = true
            install(fixture, config, panel)
            assertEquals(wire("off-over-open") to wire("off-over-open"), reads(fixture), "something else has ADB on")
            // The owner turns Network ADB on (Panel Assistant takes the listener over), then off, which closes it.
            // No refresh lands in between: the snapshot still holds the observation from before the ON, under the
            // same flags (not persisted, no lease) that hold again now.
            config.setNetworkAdbEnabled(true)
            config.setNetworkAdbEnabled(false)
            panel.listening = false
            val closed = wire("off-over-open-unattributed")
            assertEquals(closed, read(fixture, "/api/v1/config"), "an observation from an earlier ownership period")
            awaitObservationUnder(persisted = false, epoch = Config.networkAdbOwnershipEpoch.get())
            assertEquals(closed to closed, reads(fixture), "once the refresh it started is published")
        }

    @Test fun `a port the panel only requests reads as ADB on for the network, as the note says`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            panel.portRequestedOnly = true
            install(fixture, config, panel)
            assertEquals(wire("port-requested-only") to wire("port-requested-only"), reads(fixture))
        }

    @Test fun `a lease released during a read never shows Network ADB off with no lease over a saved ON`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            // The owner's Network ADB ON is saved while Keep ADB off's lease holds ADB; the lease is then given back
            // (Keep ADB off OFF, or the owner's ON) and lands while a read is being answered.
            config.setNetworkAdbEnabled(true)
            panel.listening = true
            ManagedNetworkAdb.managed = true
            install(fixture, config, panel)
            val heldOrReleased = setOf(
                Adb(networkAdb = false, keepOff = false, managed = true, external = false, pending = null, ownerSwitch = "available", hardened = false),
                Adb(networkAdb = true, keepOff = false, managed = false, external = false, pending = null, ownerSwitch = null, hardened = false),
            )
            // Every other collaborator a read calls lets the release land: before, between or after its lease sample.
            val release = { ManagedNetworkAdb.managed = false }
            for (path in listOf("/api/v1/config", "/api/v1/config/values")) for (hook in listOf("configLiveValues", "pendingLiveSettings", "stalledLiveSettings")) {
                ManagedNetworkAdb.managed = true
                setField(fixture.server, "configLiveValues", { mapOf("network_adb" to panel.adb.isPersisted().toString()) })
                setField(fixture.server, "pendingLiveSettings", { emptyMap<String, String>() })
                setField(fixture.server, "stalledLiveSettings", { emptySet<String>() })
                when (hook) {
                    "configLiveValues" -> setField(fixture.server, hook, {
                        mapOf("network_adb" to panel.adb.isPersisted().toString()).also { release() }
                    })
                    "pendingLiveSettings" -> setField(fixture.server, hook, { release(); emptyMap<String, String>() })
                    else -> setField(fixture.server, hook, { release(); emptySet<String>() })
                }
                val read = read(fixture, path)
                assertTrue(read in heldOrReleased, "$path with the release in $hook: $read")
            }
        }


    @Test fun `a lease released during a read under Hardened mode never offers the owner switch`() =
        withFullReadServer { config, fixture ->
            val panel = Panel(config)
            panel.listening = true
            ManagedNetworkAdb.managed = true
            ManagedNetworkAdb.owner = object : ManagedNetworkAdb.Owner {
                override fun hardened() = true
                override fun release() = false
                override fun reconcile() {}
                override fun <T> turn(refuseIfLate: Boolean, waiting: T, press: () -> T): T = press()
            }
            install(fixture, config, panel)
            for (path in listOf("/api/v1/config", "/api/v1/config/values")) {
                ManagedNetworkAdb.managed = true
                // The release lands after the read sampled the lease and before it answers for the owner switch.
                setField(fixture.server, "pendingLiveSettings", { ManagedNetworkAdb.managed = false; emptyMap<String, String>() })
                val read = read(fixture, path)
                assertEquals(null, read.ownerSwitch, "$path: Hardened mode keeps the switch from opening ADB: $read")
            }
        }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }
}
