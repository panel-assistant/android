package io.panelassistant.android.panelassistant

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PanelAssistantBluetoothTest {
    private var nowMs = 10_000L
    private val grants = mutableListOf<Boolean>()
    private fun sender(source: String? = null) = PanelAssistantBluetooth(
        elapsedNanos = { nowMs * 1_000_000L }, source = { source }, onGrant = { grants += it },
    ).also { it.open(true) }

    private fun nanos(ms: Long) = ms * 1_000_000L
    private val ad = byteArrayOf(2, 1, 6, 3, 3, 0xAA.toByte(), 0xFE.toByte())

    private fun JSONObject.adverts(): List<JSONObject> =
        getJSONArray("adverts").let { a -> (0 until a.length()).map(a::getJSONObject) }

    @Test fun `the window keeps the latest advert per address and closes after the window`() {
        val ble = sender()
        ble.record("aa:bb:cc:dd:ee:01", -80, ad + ByteArray(20), nanos(nowMs))
        nowMs += 100
        ble.record("AA:BB:CC:DD:EE:01", -60, ad, nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:02", -70, ad, nanos(nowMs))
        assertNull("window still open", ble.next(1, 0, "tok"))
        nowMs += PanelAssistantBluetooth.BATCH_WINDOW_MS
        val batch = ble.next(7, 0, "tok")!!
        assertEquals(PanelBleWire.COMMAND, batch.getString("type"))
        assertEquals(7L, batch.getLong("id"))
        assertEquals("tok", batch.getString("session"))
        assertEquals(0, batch.getInt("dropped"))
        val adverts = batch.adverts()
        assertEquals(listOf("AA:BB:CC:DD:EE:01", "AA:BB:CC:DD:EE:02"), adverts.map { it.getString("address") })
        assertEquals(-60, adverts[0].getInt("rssi"))
        assertEquals(Base64.getEncoder().encodeToString(ad), adverts[0].getString("raw"))
        assertEquals(PanelAssistantBluetooth.BATCH_WINDOW_MS, adverts[0].getLong("age_ms"))
    }

    @Test fun `one batch is outstanding and the next waits for its result`() {
        val ble = sender()
        ble.record("AA:BB:CC:DD:EE:01", -60, ad, nanos(nowMs))
        nowMs += 1_000
        ble.next(1, 0, "tok")!!
        ble.record("AA:BB:CC:DD:EE:02", -60, ad, nanos(nowMs))
        nowMs += 1_000
        assertNull(ble.next(2, 0, "tok"))
        assertEquals(PanelAssistantBluetooth.ACK_TIMEOUT_MS, ble.deadline(0))
        assertFalse("another id is not ours", ble.result(99, true, null))
        assertTrue(ble.result(1, true, null))
        assertEquals(listOf("AA:BB:CC:DD:EE:02"), ble.next(3, 0, "tok")!!.adverts().map { it.getString("address") })
    }

    @Test fun `dropped counts overflow and refusals until a batch is accepted`() {
        val ble = sender()
        for (i in 0 until PanelBleWire.MAX_ADVERTS + 3) {
            ble.record("AA:BB:CC:DD:%02X:%02X".format(i / 256, i % 256), -50, ad, nanos(nowMs))
        }
        nowMs += 1_000
        val first = ble.next(1, 0, "tok")!!
        assertEquals(PanelBleWire.MAX_ADVERTS, first.getJSONArray("adverts").length())
        assertEquals(3, first.getInt("dropped"))
        ble.result(1, false, "schema")
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        nowMs += 1_000
        val second = ble.next(2, 0, "tok")!!
        assertEquals(3 + PanelBleWire.MAX_ADVERTS, second.getInt("dropped"))
        ble.result(2, true, null)
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        nowMs += 1_000
        assertEquals(0, ble.next(3, 0, "tok")!!.getInt("dropped"))
    }

    @Test fun `malformed and stale adverts are dropped, never sent`() {
        val ble = sender()
        ble.record("not-a-mac", -50, ad, nanos(nowMs))
        ble.record(PanelBleWire.HIDDEN_ADDRESS, -50, ad, nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:01", 21, ad, nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:02", -128, ad, nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:03", -50, ByteArray(31), nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:04", -50, ByteArray(256) { 1 }, nanos(nowMs))
        ble.record("AA:BB:CC:DD:EE:05", -50, ad, nanos(nowMs - 70_000))
        ble.record("AA:BB:CC:DD:EE:06", -127, ad, nanos(nowMs + 5))
        nowMs += 1_000
        val batch = ble.next(1, 0, "tok")!!
        assertEquals(listOf("AA:BB:CC:DD:EE:06"), batch.adverts().map { it.getString("address") })
        assertEquals(7, batch.getInt("dropped"))
    }

    @Test fun `adverts collected before the scan stopped are never sent`() {
        val ble = sender()
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        ble.discard()
        nowMs += 1_000
        assertNull(ble.next(1, 0, "tok"))
        assertNull(ble.deadline(0))
    }

    @Test fun `age is never negative`() {
        val ble = sender()
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs + 5_000))
        nowMs += 1_000
        assertEquals(0L, ble.next(1, 0, "tok")!!.adverts().single().getLong("age_ms"))
    }

    @Test fun `nothing is collected or sent without a grant, and bluetooth_not_granted revokes it`() {
        val ble = PanelAssistantBluetooth({ nowMs * 1_000_000L }, onGrant = { grants += it })
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        nowMs += 1_000
        assertNull(ble.next(1, 0, "tok"))
        ble.open(true)
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        nowMs += 1_000
        ble.next(2, 0, "tok")!!
        assertTrue(ble.result(2, false, PanelBleWire.CODE_NOT_GRANTED))
        assertFalse(ble.granted())
        assertEquals(listOf(true, false), grants)
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        nowMs += 1_000
        assertNull(ble.next(3, 0, "tok"))
    }

    @Test fun `the loop is woken once per window, not per advert`() {
        val ble = sender()
        ble.record("AA:BB:CC:DD:EE:01", -50, ad, nanos(nowMs))
        assertTrue(ble.wake.tryReceive().isSuccess)
        ble.record("AA:BB:CC:DD:EE:02", -50, ad, nanos(nowMs))
        assertFalse(ble.wake.tryReceive().isSuccess)
        assertEquals(500L + 1_000L, ble.deadline(500L))
    }

    @Test fun `raw keeps whole AD structures and drops the zero padding`() {
        assertEquals(listOf<Byte>(2, 0, 1), PanelBleWire.adStructures(byteArrayOf(2, 0, 1, 0, 0)).toList())
        assertEquals(0, PanelBleWire.adStructures(ByteArray(4)).size)
        // A last structure whose data ends in zero (manufacturer data FF 4C 00 then 00) stays whole.
        assertEquals(listOf<Byte>(2, 1, 6, 4, -1, 0x4C, 0, 0),
            PanelBleWire.adStructures(byteArrayOf(2, 1, 6, 4, -1, 0x4C, 0, 0, 0, 0)).toList())
        // An unpadded record that ends in a zero data byte is returned as it is.
        assertEquals(listOf<Byte>(2, 0x0A, 0), PanelBleWire.adStructures(byteArrayOf(2, 0x0A, 0)).toList())
        // A structure overrunning the record is dropped.
        assertEquals(listOf<Byte>(2, 1, 6), PanelBleWire.adStructures(byteArrayOf(2, 1, 6, 9, -1, 1)).toList())
    }

    @Test fun `the hello offer carries only a real source`() {
        assertEquals("""{"version":1}""", PanelBleWire.offer(null).toString())
        assertEquals("""{"version":1}""", PanelBleWire.offer("02:00:00:00:00:00").toString())
        assertEquals("AA:BB:CC:DD:EE:FF", PanelBleWire.offer("aa:bb:cc:dd:ee:ff\n").getString("source"))
        val identity = PanelAssistantHelloIdentity("a".repeat(64), "1.1.0", 1)
        val hello = JSONObject(PanelAssistantTransportProtocol.hello(1L, identity, bluetooth = sender("AA:BB:CC:DD:EE:FF").hello()))
        assertEquals(JSONObject().put("version", 1).put("source", "AA:BB:CC:DD:EE:FF").toString(), hello.getJSONObject("bluetooth").toString())
        assertFalse(JSONObject(PanelAssistantTransportProtocol.hello(1L, identity)).has("bluetooth"))
    }

    @Test fun `the hello result grants bluetooth only at version 1 and report_ble is in the contract`() {
        fun session(bluetooth: Any?) = (PanelAssistantTransportProtocol.helloOutcome(
            JSONObject().put("id", 1).put("type", "result").put("success", true).put("result", JSONObject()
                .put("protocol", 5).put("session", "opaque").put("capabilities", JSONArray())
                .put("integration", JSONObject().put("version", "1.1.0"))
                .apply { if (bluetooth != null) put("bluetooth", bluetooth) }),
            1L,
        ) as PanelAssistantHelloOutcome.Accepted).session.bluetooth
        assertFalse(session(null))
        assertTrue(session(JSONObject().put("version", 1).put("source", "AA:BB:CC:DD:EE:FF")))
        assertFalse(session(JSONObject().put("version", 2)))
        assertFalse(session("yes"))
        assertTrue(PanelAssistantTransportProtocol.CANONICAL_CONTRACT.contains("\"panel_assistant/report_ble\""))
        assertTrue(PanelAssistantTransportProtocol.CAPABILITIES.size <= 16)
    }

    @Test fun `status follows owner intent, then permission, location, radio, grant and start`() {
        val on = PanelBleConditions(switchOn = true, granted = true, permissionsHeld = true, locationOn = true,
            sdkInt = 30, bluetoothOn = true, startFailed = false)
        fun s(c: PanelBleConditions) = PanelBleWire.status(c).wire
        assertEquals("scanning", s(on))
        assertEquals("off", s(on.copy(switchOn = false, permissionsHeld = false, granted = false)))
        assertEquals("permission_needed", s(on.copy(permissionsHeld = false, locationOn = false)))
        assertEquals("location_off", s(on.copy(locationOn = false, bluetoothOn = false)))
        assertEquals("location_off", s(on.copy(locationOn = false, sdkInt = 31)))
        assertEquals("location_off", s(on.copy(locationOn = false, sdkInt = 34)))
        assertEquals("bluetooth_off", s(on.copy(bluetoothOn = false, granted = false)))
        assertEquals("not_granted", s(on.copy(granted = false, startFailed = true)))
        assertEquals("failed", s(on.copy(startFailed = true)))
        assertEquals(
            listOf("scanning", "off", "permission_needed", "location_off", "bluetooth_off", "not_granted", "failed"),
            PanelBleStatus.entries.map { it.wire },
        )
    }

    @Test fun `the start guard defers a fifth start within thirty seconds instead of dropping it`() {
        val guard = PanelBleStartGuard()
        repeat(4) { assertNull(guard.admit(1_000L + it)) }
        assertEquals(31_000L, guard.admit(2_000L))
        assertNull(guard.admit(31_000L))
        assertEquals(31_001L, guard.admit(31_000L))
    }

    @Test fun `results from a stopped or replaced scan are not recorded`() {
        val queue = ArrayDeque<() -> Unit>()
        var current: Any? = null
        val recorded = mutableListOf<String>()
        val gate = PanelBleResultGate<String>({ queue.addLast(it) }, { current }, { recorded += it })
        val first = Any()
        val second = Any()

        current = first
        gate.offer(first, "live")
        gate.offer(first, "after stop")
        queue.removeFirst()()
        current = null // stopped while a result was still queued
        queue.removeFirst()()

        current = second // replaced: the old scan's late result is not the new scan's
        gate.offer(first, "late from first")
        gate.offer(second, "from second")
        while (queue.isNotEmpty()) queue.removeFirst()()

        assertEquals(listOf("live", "from second"), recorded)
    }
}
