package io.panelassistant.android.bluetooth

import io.panelassistant.android.panelassistant.PanelBleWire
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** What a link was last asked for; a reply to another step is not its answer. */
internal enum class PanelGattStep { CONNECT, MTU, DISCOVER, READ, WRITE, READ_DESCRIPTOR, WRITE_DESCRIPTOR }

/** Android's answer to one step. [step] is null when the link ended instead. */
internal class PanelGattReply(val step: PanelGattStep?, val status: Int, val value: ByteArray? = null, val mtu: Int = 0)

/** What a link tells its connection, from any thread. */
internal interface PanelGattEvents {
    fun replied(reply: PanelGattReply)
    fun notified(handle: Int, value: ByteArray)
    fun lost(status: Int)
}

/**
 * One device's link; Android's in production, a fake in tests. Each call that returns Boolean starts one step,
 * which ends in [PanelGattEvents.replied] or [PanelGattEvents.lost], and returns false when it could not start.
 */
internal interface PanelGattLink {
    fun requestMtu(): Boolean
    fun discover(): Boolean

    /** The discovered services as the wire carries them, with the handles this link gave them. */
    fun services(): JSONArray
    fun read(handle: Int): Boolean
    fun write(handle: Int, value: ByteArray, response: Boolean): Boolean
    fun readDescriptor(handle: Int): Boolean
    fun writeDescriptor(handle: Int, value: ByteArray): Boolean

    /** Notifications or indications of a characteristic, on or off; ends as a descriptor write. */
    fun notify(handle: Int, on: Boolean): Boolean
    fun close()
}

/** Starts a link to a device the panel has heard, or null when it has not. The link's first step is CONNECT. */
internal fun interface PanelGattRadio {
    fun open(address: String, events: PanelGattEvents): PanelGattLink?
}

/**
 * Bluetooth connections Home Assistant makes through this panel (protocol section 27).
 *
 * A connection belongs to the Panel Assistant session that asked for it and never outlives it: each session
 * gets its own [Session], and closing it closes every link. No Android types, so every path can be tested.
 */
internal class PanelGattHub(
    private val radio: PanelGattRadio,
    /** How many connections the panel can hold now; 0 while it cannot connect at all. */
    private val limit: () -> Int,
) {
    @Volatile private var current: Session? = null

    /** Connections for a new session. [send] asks the session to send a [Session.report] when it next can. */
    fun open(send: (Session) -> Unit): Session = Session(send).also {
        current = it
        it.refresh()
    }

    /** The switch, a permission or Bluetooth may have changed: read [limit] again. */
    fun refresh() { current?.refresh() }

    internal inner class Session(private val send: (Session) -> Unit) : AutoCloseable {
        private val lock = Any()
        private val connections = LinkedHashMap<String, Connection>()
        private val events = ArrayDeque<Event>()
        private var known: Int? = null
        private var reportDue = false
        private var closed = false

        /** Android connects reliably to one device at a time. */
        private val connecting = Mutex()

        /** Answers a request, or null when its arguments are not valid. */
        suspend fun request(op: String, args: JSONObject): JSONObject? {
            val id = (args.opt("conn") as? String)?.takeIf { it.length in 1..MAX_ID } ?: return null
            if (op == PanelBleWire.CONNECT) {
                val address = PanelBleWire.address(args.opt("address") as? String) ?: return null
                val timeout = (args.opt("timeout_ms") as? Int)?.takeIf { it in 1..MAX_CONNECT_MS } ?: return null
                return connect(id, address, timeout.toLong())
            }
            val connection = synchronized(lock) { connections[id] }
            if (op == PanelBleWire.DISCONNECT) {
                connection?.lost(STATUS_LOCAL)
                return JSONObject()
            }
            return operate(connection, args)
        }

        private suspend fun connect(id: String, address: String, timeoutMs: Long): JSONObject {
            val connection = synchronized(lock) {
                // [known], not a new reading: [refresh] closes what it finds here when that number becomes 0.
                if (closed || connections.size >= (known ?: 0) || id in connections) return error("no_slot")
                Connection(id, address).also { connections[id] = it }
            }
            reportSoon()
            var up = false
            try {
                // Waiting for another attempt to finish counts: Home Assistant is waiting too.
                val answer = withTimeoutOrNull(timeoutMs) { connecting.withLock { establish(connection) } }
                    ?: error("timeout")
                up = !answer.has("error")
                return answer
            } finally {
                if (!up) connection.lost(STATUS_LOCAL)
            }
        }

        private suspend fun establish(connection: Connection): JSONObject {
            connection.ask(PanelGattStep.CONNECT) {
                val link = radio.open(connection.address, connection) ?: return error("not_found")
                if (!connection.attach(link)) link.close()
                true
            }.problem()?.let { return it }
            val mtu = connection.ask(PanelGattStep.MTU) { it?.requestMtu() == true }
            if (mtu.step == null) return error("disconnected", mtu.status)
            connection.ask(PanelGattStep.DISCOVER) { it?.discover() == true }.problem()?.let { return it }
            val services = connection.link()?.services() ?: return error("disconnected")
            if (services.length() == 0) return error("failed")
            if (!connection.answer()) return error("disconnected")
            return JSONObject().put("mtu", if (mtu.status == 0) mtu.mtu else DEFAULT_MTU).put("services", services)
        }

        private suspend fun operate(connection: Connection?, args: JSONObject): JSONObject? {
            val handle = args.opt("handle") as? Int ?: return null
            val value = (args.opt("value") as? String)?.let {
                runCatching { Base64.getDecoder().decode(it) }.getOrNull()?.takeIf { bytes -> bytes.size <= MAX_VALUE } ?: return null
            }
            val step: PanelGattStep
            val begin: (PanelGattLink) -> Boolean
            when (args.opt("action")) {
                "read" -> { step = PanelGattStep.READ; begin = { it.read(handle) } }
                "write" -> {
                    val bytes = value ?: return null
                    val response = args.opt("response") as? Boolean ?: return null
                    step = PanelGattStep.WRITE
                    begin = { it.write(handle, bytes, response) }
                }
                "read_descriptor" -> { step = PanelGattStep.READ_DESCRIPTOR; begin = { it.readDescriptor(handle) } }
                "write_descriptor" -> {
                    val bytes = value ?: return null
                    step = PanelGattStep.WRITE_DESCRIPTOR
                    begin = { it.writeDescriptor(handle, bytes) }
                }
                "notify" -> { step = PanelGattStep.WRITE_DESCRIPTOR; begin = { it.notify(handle, true) } }
                "stop_notify" -> { step = PanelGattStep.WRITE_DESCRIPTOR; begin = { it.notify(handle, false) } }
                else -> return null
            }
            if (connection == null) return error("disconnected")
            val reply = withTimeoutOrNull(OPERATION_MS) {
                connection.operations.withLock { connection.ask(step) { link -> link != null && begin(link) } }
            }
            if (reply == null) {
                // Android's own state is unknown now, and it runs nothing else on this link until it settles.
                connection.lost(STATUS_LOCAL)
                return error("timeout")
            }
            return reply.problem() ?: JSONObject().apply {
                if (step == PanelGattStep.READ || step == PanelGattStep.READ_DESCRIPTOR) {
                    put("value", Base64.getEncoder().encodeToString(reply.value ?: ByteArray(0)))
                }
            }
        }

        fun refresh() {
            val ending = synchronized(lock) {
                // Read and stored as one, so an older reading never replaces a newer one.
                val now = limit()
                if (closed || known == now) return
                known = now
                if (now == 0) connections.values.toList() else emptyList()
            }
            ending.forEach { it.lost(STATUS_LOCAL) }
            reportSoon()
        }

        /** The report to send now: the whole state, and the events that waited, oldest first. */
        fun report(): JSONObject {
            val message = JSONObject()
            val more = synchronized(lock) {
                reportDue = false
                val leaving = JSONArray()
                while (events.isNotEmpty() && leaving.length() < MAX_EVENTS) {
                    val event = events.removeFirst()
                    if (event.data) event.connection.waiting--
                    leaving.put(event.json)
                }
                message.put("limit", known ?: 0)
                    .put("allocated", JSONArray(connections.values.map { it.address }))
                    .put("events", leaving)
                events.isNotEmpty()
            }
            if (more) reportSoon()
            return message
        }

        /** One report waits at a time, and carries every change made before it leaves. */
        private fun reportSoon() {
            synchronized(lock) {
                if (closed || reportDue) return
                reportDue = true
            }
            send(this)
        }

        override fun close() {
            val ending = synchronized(lock) {
                closed = true
                events.clear()
                connections.values.toList()
            }
            ending.forEach { it.lost(STATUS_LOCAL) }
        }

        private inner class Event(val connection: Connection, val data: Boolean, val json: JSONObject)

        private inner class Connection(val id: String, val address: String) : PanelGattEvents {
            /** Android runs one operation at a time on a link. */
            val operations = Mutex()
            var waiting = 0
            private var link: PanelGattLink? = null
            private var step: PanelGattStep? = null
            private var reply: CompletableDeferred<PanelGattReply>? = null
            private var answered = false

            private fun open() = connections[id] === this

            fun link(): PanelGattLink? = synchronized(lock) { link.takeIf { open() } }

            /** False when the connection ended while its link was being made. */
            fun attach(made: PanelGattLink): Boolean = synchronized(lock) { open().also { if (it) link = made } }

            /** Home Assistant is told it is up, so from here its end is reported too. */
            fun answer(): Boolean = synchronized(lock) { open().also { if (it) answered = true } }

            /** Start [next] with [begin] and wait for its reply, or for the link to end. */
            suspend inline fun ask(next: PanelGattStep, begin: (PanelGattLink?) -> Boolean): PanelGattReply {
                val expected = CompletableDeferred<PanelGattReply>()
                val at = synchronized(lock) {
                    if (!open()) return PanelGattReply(null, STATUS_LOCAL)
                    step = next
                    reply = expected
                    link
                }
                return if (begin(at)) expected.await() else PanelGattReply(next, STATUS_REFUSED)
            }

            override fun replied(reply: PanelGattReply) {
                synchronized(lock) { this.reply.takeIf { step == reply.step } }?.complete(reply)
            }

            override fun notified(handle: Int, value: ByteArray) {
                val full = synchronized(lock) {
                    if (!open()) return
                    if (waiting >= MAX_WAITING) return@synchronized true
                    waiting++
                    events += Event(this, true, JSONObject().put("conn", id).put("handle", handle)
                        .put("value", Base64.getEncoder().encodeToString(value)))
                    false
                }
                // A device that outruns the session loses its connection, never some of its data in silence.
                if (full) lost(STATUS_LOCAL) else reportSoon()
            }

            override fun lost(status: Int) {
                val (ending, asked) = synchronized(lock) {
                    if (!connections.remove(id, this)) return
                    if (answered && !closed) {
                        events += Event(this, false, JSONObject().put("conn", id).put("closed", status))
                    }
                    link to reply
                }
                ending?.close()
                asked?.complete(PanelGattReply(null, status))
                reportSoon()
            }
        }
    }

    companion object {
        const val MAX_EVENTS = 64
        /** Notifications of one device that may wait for the session before its connection is closed. */
        const val MAX_WAITING = 256
        /** The longest attribute value Bluetooth allows. */
        const val MAX_VALUE = 512
        const val MAX_CONNECT_MS = 30_000
        const val OPERATION_MS = 30_000L
        private const val MAX_ID = 64
        private const val DEFAULT_MTU = 23
        /** The panel or Home Assistant ended the link: Android's `GATT_CONN_TERMINATE_LOCAL_HOST`. */
        const val STATUS_LOCAL = 0x16
        /** Android's `GATT_FAILURE`: it would not start the step. */
        const val STATUS_REFUSED = 0x101

        private fun error(code: String, status: Int? = null): JSONObject =
            JSONObject().put("error", code).apply { if (status != null) put("status", status) }

        private fun PanelGattReply.problem(): JSONObject? = when {
            step == null -> error("disconnected", status)
            status != 0 -> error("failed", status)
            else -> null
        }
    }
}
