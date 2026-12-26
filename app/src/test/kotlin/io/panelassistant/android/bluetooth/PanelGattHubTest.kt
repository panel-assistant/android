package io.panelassistant.android.bluetooth

import io.panelassistant.android.panelassistant.PanelAssistantManagement
import io.panelassistant.android.panelassistant.PanelAssistantManagementRequests
import io.panelassistant.android.panelassistant.PanelAssistantRelayOrigin
import io.panelassistant.android.panelassistant.PanelAssistantSession
import io.panelassistant.android.panelassistant.PanelAssistantSessionEvent
import io.panelassistant.android.panelassistant.PanelBleWire
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import kotlin.concurrent.thread

/** Bluetooth connections as Panel Assistant asks for them: requests on a session, against scripted devices. */
@OptIn(ExperimentalCoroutinesApi::class)
class PanelGattHubTest {
    /** A device that answers each step at once unless a test holds or fails that step. */
    private class Device(val events: PanelGattEvents) : PanelGattLink {
        val asked = mutableListOf<String>()
        var closed = false
        val silent = mutableSetOf<PanelGattStep>()
        val failing = mutableMapOf<PanelGattStep, Int>()

        fun answer(step: PanelGattStep, value: ByteArray? = null, mtu: Int = 0) =
            events.replied(PanelGattReply(step, failing[step] ?: 0, value, mtu))

        private fun step(name: String, step: PanelGattStep, value: ByteArray? = null, mtu: Int = 0): Boolean {
            asked += name
            if (step !in silent) answer(step, value, mtu)
            return true
        }

        override fun requestMtu() = step("mtu", PanelGattStep.MTU, mtu = 185)
        override fun discover() = step("discover", PanelGattStep.DISCOVER)
        override fun services() = JSONArray("""[{"uuid":"$SERVICE","handle":1,"characteristics":[]}]""")
        override fun read(handle: Int) = handle != UNKNOWN && step("read $handle", PanelGattStep.READ, byteArrayOf(1, 2))
        override fun write(handle: Int, value: ByteArray, response: Boolean) =
            step("write $handle ${value.toList()} $response", PanelGattStep.WRITE)
        override fun readDescriptor(handle: Int) = step("read descriptor $handle", PanelGattStep.READ_DESCRIPTOR, byteArrayOf(3))
        override fun writeDescriptor(handle: Int, value: ByteArray) =
            step("write descriptor $handle ${value.toList()}", PanelGattStep.WRITE_DESCRIPTOR)
        override fun notify(handle: Int, on: Boolean) = step("notify $handle $on", PanelGattStep.WRITE_DESCRIPTOR)
        override fun close() { closed = true }
    }

    private inner class Rig(private val test: TestScope, granted: Boolean = true) {
        @Volatile var limit = 2
        private var switchingOff: Thread? = null
        /** Set to have another thread turn the switch off just as the panel's number is read. */
        var offDuringRead = false
        val devices = LinkedHashMap<String, Device>()
        /** Addresses whose device does not take the connection by itself. */
        val slow = mutableSetOf<String>()
        var prepare: Device.() -> Unit = {}
        val hub = PanelGattHub({ address, events ->
            if (address == UNHEARD) null else Device(events).also {
                devices[address] = it
                it.prepare()
                if (address !in slow) it.answer(PanelGattStep.CONNECT)
            }
        }, {
            limit.also {
                if (offDuringRead) {
                    offDuringRead = false
                    val other = thread { limit = 0; refresh() }
                    // Its refresh has finished, or waits for this read to be stored.
                    while (other.state != Thread.State.TERMINATED && other.state != Thread.State.BLOCKED) Thread.onSpinWait()
                    switchingOff = other
                }
            }
        })
        private fun refresh() { hub.refresh() }

        /** The switch is off, and everything that announces it has run. */
        fun switchedOff() {
            switchingOff?.join() ?: run { limit = 0; hub.refresh() }
        }
        private val management = PanelAssistantManagement.of({ error("snapshot") }, { _, _ -> null }, bluetoothConnections = hub)
        val session = PanelAssistantSession(5, "session", listOf("management"), "1", bluetoothConnections = granted)
        val requests = PanelAssistantManagementRequests(test.backgroundScope, management, session, { test.testScheduler.currentTime })
        private var commands = 0
        private var messages = 0L

        fun send(op: String, args: JSONObject, origin: PanelAssistantRelayOrigin? = null): String {
            val command = "c${++commands}"
            requests.onRequest(PanelAssistantSessionEvent.Manage(command, "session", op, null, 10_000, args, origin = origin))
            test.runCurrent()
            return command
        }

        /** Everything the session would send now, in order. */
        fun sent(): List<JSONObject> = generateSequence { requests.next(++messages)?.let(::JSONObject) }.toList()

        fun connect(conn: String, address: String = A, timeout: Int = 20_000) = send(
            PanelBleWire.CONNECT, JSONObject().put("conn", conn).put("address", address).put("timeout_ms", timeout),
        )

        fun operate(conn: String, action: String, handle: Int, more: JSONObject.() -> Unit = {}) = send(
            PanelBleWire.OPERATE, JSONObject().put("conn", conn).put("action", action).put("handle", handle).apply(more),
        )
    }

    private fun List<JSONObject>.answer(command: String): JSONObject =
        single { it.optString("command_id") == command }.also { assertEquals("applied", it.getString("outcome")) }.getJSONObject("result")

    private fun List<JSONObject>.reports() = filter { it.getString("type") == PanelBleWire.COMMAND_GATT }

    private fun List<JSONObject>.events(): List<JSONObject> =
        reports().flatMap { report -> report.getJSONArray("events").let { e -> List(e.length(), e::getJSONObject) } }

    private fun JSONObject.allocated() = getJSONArray("allocated").let { a -> List(a.length(), a::getString) }

    @Test fun `a device is connected, read, written and listened to, and its state is reported`() = runTest {
        val rig = Rig(this)
        val opening = rig.sent().single()
        assertEquals(PanelBleWire.COMMAND_GATT, opening.getString("type"))
        assertEquals("session", opening.getString("session"))
        assertEquals(2, opening.getInt("limit"))
        assertEquals(emptyList<String>(), opening.allocated())

        val connect = rig.connect("one")
        val connected = rig.sent()
        val up = connected.answer(connect)
        assertEquals(185, up.getInt("mtu"))
        assertEquals(SERVICE, up.getJSONArray("services").getJSONObject(0).getString("uuid"))
        assertEquals(listOf(A), connected.reports().last().allocated())

        val read = rig.operate("one", "read", 7)
        val write = rig.operate("one", "write", 8) { put("value", encoded(5, 6)).put("response", true) }
        val quick = rig.operate("one", "write", 8) { put("value", encoded(5)).put("response", false) }
        val readDescriptor = rig.operate("one", "read_descriptor", 9)
        val writeDescriptor = rig.operate("one", "write_descriptor", 9) { put("value", encoded(1, 0)) }
        val notify = rig.operate("one", "notify", 7)
        val answers = rig.sent()
        assertEquals(encoded(1, 2), answers.answer(read).getString("value"))
        assertEquals(encoded(3), answers.answer(readDescriptor).getString("value"))
        listOf(write, quick, writeDescriptor, notify).forEach { assertEquals("{}", answers.answer(it).toString()) }

        val device = rig.devices.getValue(A)
        device.events.notified(7, byteArrayOf(9))
        val event = rig.sent().events().single()
        assertEquals("one", event.getString("conn"))
        assertEquals(7, event.getInt("handle"))
        assertEquals(encoded(9), event.getString("value"))

        rig.operate("one", "stop_notify", 7)
        assertEquals(
            listOf("mtu", "discover", "read 7", "write 8 [5, 6] true", "write 8 [5] false", "read descriptor 9",
                "write descriptor 9 [1, 0]", "notify 7 true", "notify 7 false"),
            device.asked,
        )

        rig.sent()
        val disconnect = rig.send(PanelBleWire.DISCONNECT, JSONObject().put("conn", "one"))
        val gone = rig.sent()
        assertEquals("{}", gone.answer(disconnect).toString())
        assertTrue(device.closed)
        assertEquals(emptyList<String>(), gone.reports().last().allocated())
    }

    @Test fun `a connection over the panel's number is refused and takes no slot`() = runTest {
        val rig = Rig(this)
        rig.connect("one", A)
        rig.connect("two", B)
        val third = rig.connect("three", C)
        val sent = rig.sent()
        assertEquals("no_slot", sent.answer(third).getString("error"))
        assertEquals(listOf(A, B), sent.reports().last().allocated())
        assertFalse(C in rig.devices)

        rig.send(PanelBleWire.DISCONNECT, JSONObject().put("conn", "one"))
        rig.sent()
        val again = rig.connect("four", C)
        assertFalse(rig.sent().answer(again).has("error"))
    }

    @Test fun `a second attempt waits for the first inside its own time limit`() = runTest {
        val rig = Rig(this).apply { slow += A }
        val first = rig.connect("one", A)
        val second = rig.connect("two", B, timeout = 5_000)
        assertFalse(B in rig.devices)
        advanceTimeBy(5_001)
        val late = rig.sent()
        assertEquals("timeout", late.answer(second).getString("error"))
        assertEquals(listOf(A), late.reports().last().allocated())

        val third = rig.connect("three", B)
        assertFalse(B in rig.devices)
        rig.devices.getValue(A).answer(PanelGattStep.CONNECT)
        runCurrent()
        val sent = rig.sent()
        assertFalse(sent.answer(first).has("error"))
        assertFalse(sent.answer(third).has("error"))
    }

    @Test fun `an attempt that takes too long, fails or was never heard is closed and frees its slot`() = runTest {
        val rig = Rig(this).apply { slow += listOf(A, B) }
        val slow = rig.connect("one", A, timeout = 1_000)
        advanceTimeBy(1_001)
        assertEquals("timeout", rig.sent().answer(slow).getString("error"))
        assertTrue(rig.devices.getValue(A).closed)

        val lost = rig.connect("two", B)
        rig.devices.getValue(B).events.lost(133)
        runCurrent()
        rig.sent().let { sent ->
            assertEquals("disconnected", sent.answer(lost).getString("error"))
            assertEquals(133, sent.answer(lost).getInt("status"))
            assertEquals("an attempt that never came up reports no end", emptyList<Any>(), sent.events())
        }
        assertTrue(rig.devices.getValue(B).closed)

        assertEquals("not_found", rig.sent().let { rig.connect("three", UNHEARD).let { rig.sent().answer(it) } }.getString("error"))

        rig.prepare = { failing[PanelGattStep.DISCOVER] = 129 }
        val undiscovered = rig.connect("four", C)
        val sent = rig.sent()
        assertEquals(129, sent.answer(undiscovered).getInt("status"))
        assertTrue(rig.devices.getValue(C).closed)
        assertEquals(emptyList<String>(), sent.reports().last().allocated())
    }

    @Test fun `a refused packet size is not a failed connection`() = runTest {
        val rig = Rig(this).apply { prepare = { failing[PanelGattStep.MTU] = 6 } }
        val connect = rig.connect("one")
        assertEquals(23, rig.sent().answer(connect).getInt("mtu"))
    }

    @Test fun `Home Assistant can give up an attempt that is still running or still waiting`() = runTest {
        val rig = Rig(this).apply { slow += A }
        val running = rig.connect("one", A)
        val waiting = rig.connect("two", B)
        rig.send(PanelBleWire.DISCONNECT, JSONObject().put("conn", "two"))
        rig.send(PanelBleWire.DISCONNECT, JSONObject().put("conn", "one"))
        val sent = rig.sent()
        assertEquals("disconnected", sent.answer(running).getString("error"))
        assertEquals("disconnected", sent.answer(waiting).getString("error"))
        assertTrue(rig.devices.getValue(A).closed)
        assertFalse("the one that waited never starts", B in rig.devices)
        assertEquals(emptyList<String>(), sent.reports().last().allocated())
    }

    @Test fun `a device that leaves ends its waiting operation and is reported once`() = runTest {
        val rig = Rig(this)
        rig.connect("one")
        val device = rig.devices.getValue(A)
        device.silent += PanelGattStep.READ
        val read = rig.operate("one", "read", 7)
        rig.sent()
        device.events.lost(8)
        device.events.lost(8)
        runCurrent()
        val sent = rig.sent()
        assertEquals("disconnected", sent.answer(read).getString("error"))
        val end = sent.events().single()
        assertEquals("one", end.getString("conn"))
        assertEquals(8, end.getInt("closed"))
        assertTrue(device.closed)

        val after = rig.operate("one", "read", 7)
        assertEquals("disconnected", rig.sent().answer(after).getString("error"))
    }

    @Test fun `an operation without an answer closes the connection, and one waiting behind it fails with it`() = runTest {
        val rig = Rig(this)
        rig.connect("one")
        val device = rig.devices.getValue(A)
        device.silent += PanelGattStep.WRITE
        val stuck = rig.operate("one", "write", 8) { put("value", encoded(1)).put("response", true) }
        advanceTimeBy(1_000)
        val behind = rig.operate("one", "read", 7)
        assertFalse("one operation at a time", "read 7" in device.asked)
        // A reply to something else, such as the device changing the packet size, is not this write's answer.
        device.answer(PanelGattStep.MTU, mtu = 100)
        runCurrent()
        assertEquals(emptyList<JSONObject>(), rig.sent().filter { it.has("command_id") && it.getString("command_id") == stuck })
        advanceTimeBy(PanelGattHub.OPERATION_MS)
        val sent = rig.sent()
        assertEquals("timeout", sent.answer(stuck).getString("error"))
        assertEquals("disconnected", sent.answer(behind).getString("error"))
        assertEquals(1, sent.events().size)
        assertTrue(device.closed)
    }

    @Test fun `an operation Android will not start fails alone`() = runTest {
        val rig = Rig(this)
        rig.connect("one")
        val refused = rig.operate("one", "read", UNKNOWN)
        val fine = rig.operate("one", "read", 7)
        val sent = rig.sent()
        assertEquals("failed", sent.answer(refused).getString("error"))
        assertFalse(sent.answer(fine).has("error"))
    }

    @Test fun `a device that outruns the session loses its connection and never part of its data`() = runTest {
        val rig = Rig(this)
        rig.connect("one")
        rig.sent()
        val device = rig.devices.getValue(A)
        repeat(PanelGattHub.MAX_WAITING) { device.events.notified(7, byteArrayOf(it.toByte())) }
        assertFalse(device.closed)
        device.events.notified(7, byteArrayOf(0))
        assertTrue(device.closed)
        val sent = rig.sent()
        assertTrue(sent.reports().all { it.getJSONArray("events").length() <= PanelGattHub.MAX_EVENTS })
        val events = sent.events()
        assertEquals(List(PanelGattHub.MAX_WAITING) { encoded(it) }, events.dropLast(1).map { it.getString("value") })
        assertTrue(events.last().has("closed"))
    }

    @Test fun `what was sent no longer counts as waiting`() = runTest {
        val rig = Rig(this)
        rig.connect("one")
        val device = rig.devices.getValue(A)
        repeat(3) {
            repeat(PanelGattHub.MAX_WAITING) { device.events.notified(7, byteArrayOf(1)) }
            assertEquals(PanelGattHub.MAX_WAITING, rig.sent().events().size)
        }
        assertFalse(device.closed)
    }

    @Test fun `the switch going off while a connection starts leaves none open`() = runTest {
        val rig = Rig(this)
        rig.offDuringRead = true
        rig.connect("one")
        rig.switchedOff()
        assertTrue(rig.devices.values.all { it.closed })
        val last = rig.sent().reports().last()
        assertEquals(0, last.getInt("limit"))
        assertEquals(emptyList<String>(), last.allocated())
    }

    @Test fun `the switch going off while a session starts leaves it unable to connect`() = runTest {
        val rig = Rig(this)
        rig.offDuringRead = true
        val session = rig.hub.open {}
        rig.switchedOff()
        assertEquals(0, session.report().getInt("limit"))
        val answer = session.request(
            PanelBleWire.CONNECT, JSONObject().put("conn", "one").put("address", A).put("timeout_ms", 1_000),
        )
        assertEquals("no_slot", answer?.getString("error"))
    }

    @Test fun `the switch, Bluetooth or a permission going away closes every connection`() = runTest {
        val rig = Rig(this)
        rig.connect("one", A)
        rig.connect("two", B)
        rig.sent()
        rig.limit = 0
        rig.hub.refresh()
        val sent = rig.sent()
        assertTrue(rig.devices.values.all { it.closed })
        assertEquals(listOf("one", "two"), sent.events().map { it.getString("conn") })
        assertEquals(0, sent.reports().last().getInt("limit"))
        assertEquals("no_slot", rig.connect("three", C).let { rig.sent().answer(it) }.getString("error"))

        rig.hub.refresh()
        assertEquals("nothing changed, nothing sent", emptyList<JSONObject>(), rig.sent())
        rig.limit = 3
        rig.hub.refresh()
        assertEquals(3, rig.sent().single().getInt("limit"))
    }

    @Test fun `connections end with their session and a new session starts with none`() = runTest {
        val rig = Rig(this).apply { slow += B }
        rig.connect("one", A)
        rig.connect("two", B)
        val before = rig.devices.values.toList()
        rig.requests.close()
        runCurrent()
        assertTrue(before.all { it.closed })
        assertEquals(emptyList<JSONObject>(), rig.sent())
        // A late callback, or a change on the panel, finds nothing to do.
        before.first().events.notified(7, byteArrayOf(1))
        rig.limit = 1
        rig.hub.refresh()
        assertEquals(emptyList<JSONObject>(), rig.sent())

        var reported: PanelGattHub.Session? = null
        rig.hub.open { reported = it }
        val opening = requireNotNull(reported).report()
        assertEquals(1, opening.getInt("limit"))
        assertEquals(emptyList<String>(), opening.allocated())
    }

    @Test fun `only Panel Assistant itself may ask, on a session that granted it, with valid values`() = runTest {
        val rig = Rig(this)
        val relayed = rig.send(
            PanelBleWire.CONNECT, JSONObject().put("conn", "one").put("address", A).put("timeout_ms", 1_000),
            origin = PanelAssistantRelayOrigin("user", "connection"),
        )
        rig.sent().single { it.optString("command_id") == relayed }.let {
            assertEquals("refused", it.getString("outcome"))
            assertEquals("not_commandable", it.getString("code"))
        }
        val bad = listOf(
            rig.connect("one", "nonsense"), rig.connect("one", A, timeout = 0), rig.connect("one", A, timeout = 30_001), rig.connect("", A),
            rig.operate("one", "erase", 7), rig.operate("one", "write", 7),
            rig.operate("one", "write", 7) { put("value", "!").put("response", true) },
            rig.operate("one", "write", 7) { put("value", Base64.getEncoder().encodeToString(ByteArray(513))).put("response", true) },
        )
        val sent = rig.sent()
        bad.forEach { command ->
            val answer = sent.single { it.optString("command_id") == command }
            assertEquals("refused", answer.getString("outcome"))
            assertEquals("invalid_value", answer.getString("code"))
        }
        assertEquals(emptyMap<String, Device>(), rig.devices)

        val older = Rig(this, granted = false)
        assertEquals("an older Panel Assistant is sent nothing new", emptyList<JSONObject>(), older.sent())
        val ungranted = older.connect("one")
        assertEquals("not_commandable", older.sent().single { it.optString("command_id") == ungranted }.getString("code"))
    }

    @Test fun `the offer adds connections to the passive proxy and the grant is read apart from it`() {
        val offer = PanelBleWire.offer(A)
        assertEquals(mapOf("version" to 1, "gatt" to 1, "source" to A), offer.keys().asSequence().associateWith(offer::get))
        fun reply(bluetooth: String) = JSONObject("""{"bluetooth":$bluetooth}""")
        assertTrue(PanelBleWire.connectionsGranted(reply("""{"version":1,"gatt":1}""")))
        for (other in listOf("""{"version":1}""", """{"version":1,"gatt":2}""", """{"version":2,"gatt":1}""")) {
            assertFalse(other, PanelBleWire.connectionsGranted(reply(other)))
        }
        assertTrue(PanelBleWire.granted(reply("""{"version":1}""")))
    }

    private companion object {
        const val A = "AA:BB:CC:DD:EE:01"
        const val B = "AA:BB:CC:DD:EE:02"
        const val C = "AA:BB:CC:DD:EE:03"
        const val UNHEARD = "AA:BB:CC:DD:EE:99"
        const val UNKNOWN = 999
        const val SERVICE = "0000180f-0000-1000-8000-00805f9b34fb"
        fun encoded(vararg bytes: Int): String = Base64.getEncoder().encodeToString(ByteArray(bytes.size) { bytes[it].toByte() })
    }
}
