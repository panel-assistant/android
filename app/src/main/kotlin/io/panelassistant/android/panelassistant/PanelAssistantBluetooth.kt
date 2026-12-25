package io.panelassistant.android.panelassistant

import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** The `bluetooth_proxy` switch's `status` attribute (wire contract section 1). */
internal enum class PanelBleStatus(val wire: String) {
    SCANNING("scanning"),
    OFF("off"),
    PERMISSION_NEEDED("permission_needed"),
    LOCATION_OFF("location_off"),
    BLUETOOTH_OFF("bluetooth_off"),
    NOT_GRANTED("not_granted"),
    FAILED("failed"),
}

/** The facts one status is chosen from; each is read fresh from Android by the scanner. */
internal data class PanelBleConditions(
    val switchOn: Boolean,
    /** The live session's reply carried `bluetooth.version == 1`; false while no session is open. */
    val granted: Boolean,
    val permissionsHeld: Boolean,
    /** System location; scans need it on every API level, since BLUETOOTH_SCAN keeps location meaning. */
    val locationOn: Boolean,
    val sdkInt: Int,
    val bluetoothOn: Boolean,
    val startFailed: Boolean,
)

internal object PanelBleWire {
    const val COMMAND = "panel_assistant/report_ble"
    const val CODE_NOT_GRANTED = "bluetooth_not_granted"

    /** Connections (section 27): the offer and grant `gatt`, the panel's report, and what Panel Assistant asks. */
    const val GATT_VERSION = 1
    const val COMMAND_GATT = "panel_assistant/report_gatt"
    const val CONNECT = "bluetooth.connect"
    const val DISCONNECT = "bluetooth.disconnect"
    const val OPERATE = "bluetooth.gatt"
    val GATT_OPERATIONS = setOf(CONNECT, DISCONNECT, OPERATE)

    const val VERSION = 1
    const val MAX_ADVERTS = 256
    const val MAX_AGE_MS = 60_000L
    const val MAX_RAW_BYTES = 255
    /** What `BluetoothAdapter.getAddress()` returns to an ordinary app on Android 6.0+: never a real source. */
    const val HIDDEN_ADDRESS = "02:00:00:00:00:00"
    private val MAC = Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$")

    /**
     * Precedence, owner intent first, then what the panel would have to fix, then the radio, then the
     * session: off, permission_needed, location_off, bluetooth_off, not_granted, failed, scanning.
     */
    fun status(c: PanelBleConditions): PanelBleStatus = when {
        !c.switchOn -> PanelBleStatus.OFF
        !c.permissionsHeld -> PanelBleStatus.PERMISSION_NEEDED
        !c.locationOn -> PanelBleStatus.LOCATION_OFF
        !c.bluetoothOn -> PanelBleStatus.BLUETOOTH_OFF
        !c.granted -> PanelBleStatus.NOT_GRANTED
        c.startFailed -> PanelBleStatus.FAILED
        else -> PanelBleStatus.SCANNING
    }

    /** A usable upper-case MAC, or null for a malformed value or Android's hidden placeholder. */
    fun address(value: String?): String? =
        value?.trim()?.uppercase()?.takeIf { MAC.matches(it) && it != HIDDEN_ADDRESS && it != "00:00:00:00:00:00" }

    /**
     * The hello offer (section 2); `source` only when a real address is known. `gatt` offers connections, which
     * an older Panel Assistant drops without losing the rest.
     */
    fun offer(source: String?): JSONObject = JSONObject().put("version", VERSION).put("gatt", GATT_VERSION)
        .apply { address(source)?.let { put("source", it) } }

    /** Whether a hello result grants v1. Anything else, including an older Panel Assistant's silence, is no grant. */
    fun granted(result: JSONObject?): Boolean = result?.optJSONObject("bluetooth")?.opt("version") == VERSION

    /** Whether it also grants connections, so Panel Assistant may ask for them and `report_gatt` may be sent. */
    fun connectionsGranted(result: JSONObject?): Boolean =
        granted(result) && result?.optJSONObject("bluetooth")?.opt("gatt") == GATT_VERSION

    /**
     * The complete AD structures of a scan record. Android pads the record with zeros, so it ends at the first
     * zero length byte; a structure's own data may end in zero and is kept whole. A structure that overruns the
     * record is dropped with everything after it.
     */
    fun adStructures(bytes: ByteArray): ByteArray {
        var end = 0
        while (end < bytes.size) {
            val length = bytes[end].toInt() and 0xFF
            if (length == 0 || end + 1 + length > bytes.size) break
            end += 1 + length
        }
        return if (end == bytes.size) bytes else bytes.copyOf(end)
    }

    /** Send time minus the advert's elapsed-realtime stamp, in ms; may be negative or over the limit. */
    fun ageMs(nowNanos: Long, timestampNanos: Long): Long = (nowNanos - timestampNanos) / 1_000_000L
}

/**
 * The `report_ble` sender (contract section 3). The scanner records adverts from its binder thread; the
 * transport loop alone selects and settles batches, as with [PanelAssistantLogs]. Within a window only
 * the latest advert per address is kept; one batch is outstanding at a time and the next waits for its
 * result, collecting meanwhile. The loop is woken once per window, never per advert.
 */
internal class PanelAssistantBluetooth(
    /** Elapsed realtime in nanoseconds, the clock `ScanResult.getTimestampNanos()` uses. */
    private val elapsedNanos: () -> Long,
    private val windowMs: Long = BATCH_WINDOW_MS,
    private val source: () -> String? = { null },
    /** Told whenever the session grant starts or stops, so the scanner can follow it. */
    private val onGrant: (Boolean) -> Unit = {},
) {
    private class Advert(val address: String, val rssi: Int, val raw: ByteArray, val timestampNanos: Long)
    private data class Pending(val id: Long, val adverts: Int, val dropped: Int, val deadline: Long)

    private val window = LinkedHashMap<String, Advert>()
    private var windowEndsAt: Long? = null
    private var pending: Pending? = null
    private var dropped = 0
    private var granted = false
    private var lastNow = 0L
    val wake = Channel<Unit>(Channel.CONFLATED)

    @Synchronized fun hello(): JSONObject = PanelBleWire.offer(source())

    @Synchronized fun granted(): Boolean = granted

    fun open(grant: Boolean) {
        synchronized(this) { reset(); granted = grant }
        onGrant(grant)
    }

    fun disconnect() {
        val was = synchronized(this) { val was = granted; reset(); granted = false; was }
        if (was) onGrant(false)
    }

    private fun reset() {
        window.clear()
        windowEndsAt = null
        pending = null
        dropped = 0
    }

    /** The scan stopped: adverts it collected are never sent, because `report_ble` follows a running scan. */
    @Synchronized fun discard() {
        window.clear()
        windowEndsAt = null
    }

    /** One advert from the scanner. Malformed values are counted as dropped, never sent. */
    @Synchronized fun record(address: String?, rssi: Int, scanRecord: ByteArray?, timestampNanos: Long) {
        if (!granted) return
        val mac = PanelBleWire.address(address)
        val raw = scanRecord?.let(PanelBleWire::adStructures)
        if (mac == null || raw == null || raw.isEmpty() || raw.size > PanelBleWire.MAX_RAW_BYTES || rssi !in -127..20) {
            drop(1)
            return
        }
        if (mac !in window && window.size >= PanelBleWire.MAX_ADVERTS) {
            drop(1)
            return
        }
        window.remove(mac)
        window[mac] = Advert(mac, rssi, raw, timestampNanos)
        if (windowEndsAt == null) {
            windowEndsAt = elapsedNanos() / 1_000_000L + windowMs
            wake.trySend(Unit)
        }
    }

    /** The next batch, when the window has closed and no batch is outstanding. [now] is the loop's clock. */
    @Synchronized fun next(id: Long, now: Long, session: String): JSONObject? {
        lastNow = now
        val endsAt = windowEndsAt ?: return null
        if (!granted || pending != null || elapsedNanos() / 1_000_000L < endsAt) return null
        val sendNanos = elapsedNanos()
        val adverts = JSONArray()
        for (advert in window.values) {
            val age = PanelBleWire.ageMs(sendNanos, advert.timestampNanos).coerceAtLeast(0L)
            if (age > PanelBleWire.MAX_AGE_MS) { drop(1); continue }
            adverts.put(JSONObject().put("address", advert.address).put("rssi", advert.rssi)
                .put("raw", Base64.getEncoder().encodeToString(advert.raw)).put("age_ms", age))
        }
        window.clear()
        windowEndsAt = null
        if (adverts.length() == 0) return null
        pending = Pending(id, adverts.length(), dropped, now + ACK_TIMEOUT_MS)
        return JSONObject().put("id", id).put("type", PanelBleWire.COMMAND).put("session", session)
            .put("adverts", adverts).put("dropped", dropped)
    }

    /**
     * Settle the outstanding batch [id]; false when it is not ours. An accepted batch retires the `dropped`
     * it carried; a refused one counts its adverts as dropped. `bluetooth_not_granted` ends sending for
     * this session.
     */
    fun result(id: Long, success: Boolean, code: String?): Boolean {
        val revoked: Boolean
        synchronized(this) {
            val request = pending?.takeIf { it.id == id } ?: return false
            pending = null
            if (success) dropped -= request.dropped else drop(request.adverts)
            revoked = !success && code == PanelBleWire.CODE_NOT_GRANTED && granted
            if (revoked) { reset(); granted = false }
            if (windowEndsAt != null) wake.trySend(Unit)
        }
        if (revoked) onGrant(false)
        return true
    }

    /** When the loop must next look: the open window's close, or the outstanding batch's timeout. */
    @Synchronized fun deadline(now: Long): Long? {
        pending?.let { return it.deadline }
        val endsAt = windowEndsAt ?: return null
        return now + (endsAt - elapsedNanos() / 1_000_000L).coerceAtLeast(0L)
    }

    @Synchronized fun expire(now: Long): Boolean = pending?.let { now >= it.deadline } ?: false

    private fun drop(count: Int) { dropped = (dropped.toLong() + count).coerceAtMost(Int.MAX_VALUE.toLong()).toInt() }

    companion object {
        /**
         * The batch window. Provisional: the contract starts at 1000 ms, pending the advert-rate
         * measurement on a reference panel, which records the chosen window with its evidence.
         */
        const val BATCH_WINDOW_MS = 1_000L
        const val ACK_TIMEOUT_MS = 15_000L
    }
}

/**
 * Android blocks a sixth scan start by one app within 30 s without telling it. This guard admits at most
 * [maxStarts] starts in any [windowMs] and says when the next is allowed, so a start is deferred, never lost.
 */
internal class PanelBleStartGuard(private val maxStarts: Int = 4, private val windowMs: Long = 30_000L) {
    private val starts = ArrayDeque<Long>()

    /** Null when a start is allowed now (and records it), else the time it next will be. */
    @Synchronized fun admit(now: Long): Long? {
        while (starts.isNotEmpty() && now - starts.first() >= windowMs) starts.removeFirst()
        if (starts.size >= maxStarts) return starts.first() + windowMs
        starts.addLast(now)
        return null
    }
}
