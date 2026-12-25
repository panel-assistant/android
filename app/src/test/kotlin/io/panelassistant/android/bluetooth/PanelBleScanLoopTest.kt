package io.panelassistant.android.bluetooth

import io.panelassistant.android.panelassistant.PanelBleConditions
import io.panelassistant.android.panelassistant.PanelBleWire
import io.panelassistant.android.panelassistant.PanelBleStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The scan lifecycle driven through its worker queue, one trigger at a time, so every interleaving the
 * Android handler allows can be written down. Invariant under test: no scan runs once the loop is closed or
 * no longer wanted, and only the current scan records results.
 */
class PanelBleScanLoopTest {
    internal class Rig(var switchOn: Boolean = true, var granted: Boolean = true) {
        val queue = ArrayDeque<Runnable>()
        val delayed = mutableListOf<Pair<Runnable, Long>>()
        val running = mutableSetOf<PanelBleScan>()
        val started = mutableListOf<PanelBleScan>()
        val recorded = mutableListOf<String>()
        var permissionsHeld = true
        var bluetoothOn = true
        var locationOn = true
        var startError: String? = null
        var closedOnWorker = false
        var discards = 0
        /** The switch and Bluetooth as last passed on to the connections. */
        var passedOn: Pair<Boolean, Boolean>? = null
        var clock = 0L

        val loop = PanelBleScanLoop<String>(
            post = { queue.addLast(it) },
            postDelayed = { work, delay -> delayed += work to clock + delay },
            cancel = { work -> delayed.removeAll { it.first === work } },
            now = { clock },
            radio = object : PanelBleRadio {
                override fun start(scan: PanelBleScan): String? {
                    startError?.let { return it }
                    running += scan
                    started += scan
                    return null
                }
                override fun stop(scan: PanelBleScan) { running -= scan }
            },
            status = { failed ->
                PanelBleWire.status(PanelBleConditions(
                    switchOn, granted, permissionsHeld, locationOn, 27, bluetoothOn, failed,
                ))
            },
            switchOn = { switchOn },
            record = { recorded += it },
            discard = { discards++ },
            publish = {},
            checked = { passedOn = switchOn to bluetoothOn },
            log = {},
            onClosed = { closedOnWorker = true },
        )

        fun drain() { while (queue.isNotEmpty()) queue.removeFirst().run() }

        /** Advance the clock and run what fell due, as the handler would. */
        fun advance(ms: Long) {
            clock += ms
            val due = delayed.filter { it.second <= clock }
            delayed.removeAll(due)
            due.forEach { queue.addLast(it.first) }
            drain()
        }

        fun scanning(): PanelBleScan = running.single()
    }

    @Test fun `API 27 starts scanning with location enabled and only fused and passive providers`() {
        val rig = Rig()
        val providers = setOf("fused", "passive")
        rig.locationOn = PanelBluetoothProxy.legacyLocationOn({ 3 }, providers::contains)
        rig.loop.refresh(); rig.drain()
        assertEquals(1, rig.running.size)
    }

    @Test fun `explicit location off stops scanning even if GPS reports enabled`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        rig.locationOn = PanelBluetoothProxy.legacyLocationOn({ 0 }) { it == "gps" }
        rig.loop.refresh(); rig.drain()
        assertEquals(PanelBleStatus.LOCATION_OFF, rig.loop.status())
        assertTrue(rig.running.isEmpty())
    }

    @Test fun `unreadable location mode uses network or GPS only`() {
        fun locationWith(provider: String) =
            PanelBluetoothProxy.legacyLocationOn({ throw SecurityException() }) { it == provider }
        assertTrue(locationWith("network"))
        assertTrue(locationWith("gps"))
        assertFalse(locationWith("passive"))
    }

    @Test fun `a refresh with the switch on and a grant starts one scan`() {
        val rig = Rig()
        rig.loop.refresh(); rig.loop.refresh(); rig.drain()
        assertEquals(1, rig.started.size)
        assertEquals(1, rig.running.size)
    }

    @Test fun `external permission grant starts the scan without a new switch or session event`() {
        val rig = Rig()
        rig.permissionsHeld = false
        rig.loop.refresh(); rig.drain()
        assertEquals(PanelBleStatus.PERMISSION_NEEDED, rig.loop.status())
        assertTrue(rig.running.isEmpty())

        rig.permissionsHeld = true
        rig.advance(10_000L)
        assertEquals(1, rig.running.size)
        assertEquals(PanelBleStatus.SCANNING, rig.loop.status())
    }

    @Test fun `a grant queued behind close never starts a scan`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        rig.loop.close()
        rig.loop.grantChanged(true) // already queued when the close work runs
        rig.loop.refresh()
        rig.drain()
        assertTrue(rig.running.isEmpty())
        assertEquals(1, rig.started.size)
        assertTrue(rig.closedOnWorker)
    }

    @Test fun `close before the first scan starts nothing`() {
        val rig = Rig()
        rig.loop.refresh()
        rig.loop.close()
        rig.drain()
        assertTrue(rig.started.isEmpty())
    }

    @Test fun `the downgrade restart after close starts nothing`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        rig.loop.close() // the thread would quit; the fake keeps the delayed restart to prove the guard
        rig.drain()
        rig.advance(31 * 60_000L)
        assertTrue(rig.running.isEmpty())
        assertEquals(1, rig.started.size)
    }

    @Test fun `results from a stopped, replaced or closed scan are not recorded`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        val first = rig.scanning()
        rig.loop.result(first, "live")
        rig.drain()

        rig.switchOn = false
        rig.loop.refresh()
        rig.loop.result(first, "queued behind the stop")
        rig.drain()
        assertTrue(rig.running.isEmpty())

        rig.switchOn = true
        rig.loop.refresh(); rig.drain()
        val second = rig.scanning()
        rig.loop.result(first, "late from first")
        rig.loop.result(second, "from second")
        rig.drain()
        rig.loop.result(second, "queued before close")
        rig.loop.close()
        rig.loop.result(second, "after close")
        rig.drain()

        assertEquals(listOf("live", "from second"), rig.recorded)
    }

    @Test fun `a failure from an old scan does not fail the current one`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        val first = rig.scanning()
        rig.advance(30 * 60_000L) // the downgrade restart replaces the scan
        val second = rig.scanning()
        assertFalse(first === second)
        rig.loop.failed(first, "late failure"); rig.drain()
        assertEquals(PanelBleStatus.SCANNING, rig.loop.status())
        rig.loop.failed(second, "real failure"); rig.drain()
        assertEquals(PanelBleStatus.FAILED, rig.loop.status())
    }

    @Test fun `a failed start reports failed until a new grant retries it`() {
        val rig = Rig()
        rig.startError = "no LE scanner"
        rig.loop.refresh(); rig.drain()
        assertEquals(PanelBleStatus.FAILED, rig.loop.status())
        rig.loop.refresh(); rig.drain()
        assertTrue(rig.started.isEmpty())
        rig.startError = null
        rig.loop.grantChanged(true); rig.drain()
        assertEquals(1, rig.running.size)
    }

    @Test fun `losing the grant stops the scan and regaining it starts a new one`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        rig.granted = false
        rig.loop.grantChanged(false); rig.drain()
        assertTrue(rig.running.isEmpty())
        rig.granted = true
        rig.loop.grantChanged(true); rig.drain()
        assertEquals(2, rig.started.size)
        assertEquals(1, rig.running.size)
    }

    @Test fun `a radio state change cancels the scan without a failure callback`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        val previous = rig.scanning()

        rig.bluetoothOn = false
        rig.loop.retry(); rig.drain()
        assertEquals(PanelBleStatus.BLUETOOTH_OFF, rig.loop.status())
        assertTrue(rig.running.isEmpty())
        rig.loop.result(previous, "queued by Android before the radio stopped")
        rig.drain()
        assertTrue(rig.recorded.isEmpty())

        rig.bluetoothOn = true
        assertEquals(PanelBleStatus.OFF, rig.loop.status())
        rig.loop.retry(); rig.drain()
        assertEquals(PanelBleStatus.SCANNING, rig.loop.status())
        assertEquals(2, rig.started.size)
    }

    @Test fun `the start-rate guard defers a fifth start within 30 seconds`() {
        val rig = Rig()
        repeat(5) {
            rig.loop.refresh(); rig.drain()
            rig.switchOn = false; rig.loop.refresh(); rig.drain()
            rig.switchOn = true
        }
        assertEquals(4, rig.started.size)
        rig.loop.refresh(); rig.drain()
        assertEquals(4, rig.started.size)
        assertEquals(PanelBleStatus.OFF, rig.loop.status())
        rig.advance(30_000L)
        assertEquals(5, rig.started.size)
    }

    @Test fun `the switch or Bluetooth going off is passed on though the scan's status stays the same`() {
        val held = Rig()
        repeat(5) {
            held.loop.refresh(); held.drain()
            held.switchOn = false; held.loop.refresh(); held.drain()
            held.switchOn = true
        }
        held.loop.refresh(); held.drain()
        assertEquals("the start is held back", PanelBleStatus.OFF, held.loop.status())
        assertEquals(true to true, held.passedOn)
        held.switchOn = false; held.loop.refresh(); held.drain()
        assertEquals(PanelBleStatus.OFF, held.loop.status())
        assertEquals(false to true, held.passedOn)

        val unlocated = Rig().apply { locationOn = false }
        unlocated.loop.refresh(); unlocated.drain()
        unlocated.bluetoothOn = false; unlocated.loop.retry(); unlocated.drain()
        assertEquals(PanelBleStatus.LOCATION_OFF, unlocated.loop.status())
        assertEquals(true to false, unlocated.passedOn)
    }

    @Test fun `a scan that fails while running is released and a Bluetooth change retries it`() {
        val rig = Rig()
        rig.loop.refresh(); rig.drain()
        rig.loop.failed(rig.scanning(), "scan failed with code 2"); rig.drain()
        assertTrue(rig.running.isEmpty())
        assertEquals("the failed scan's buffered adverts are dropped", 1, rig.discards)
        assertTrue("the failed scan's restart is cancelled", rig.delayed.isEmpty())
        assertEquals(PanelBleStatus.FAILED, rig.loop.status())
        rig.loop.refresh(); rig.drain()
        assertTrue(rig.running.isEmpty())
        rig.loop.retry(); rig.drain()
        assertEquals(1, rig.running.size)
        assertEquals(PanelBleStatus.SCANNING, rig.loop.status())
    }
}
