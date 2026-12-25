package io.panelassistant.android.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Android's Bluetooth links for [PanelGattHub]; its callbacks run on [handler]. */
@SuppressLint("MissingPermission")
internal class PanelGattAndroid(
    private val context: Context,
    private val handler: Handler,
    /**
     * The device as a scan reported it. A device made from an address alone counts as having a public address,
     * and most battery devices use a random one.
     */
    private val heard: (String) -> BluetoothDevice?,
) : PanelGattRadio {
    override fun open(address: String, events: PanelGattEvents): PanelGattLink? {
        val device = heard(address) ?: return null
        val link = Link(events)
        link.gatt = device.connectGatt(
            context, false, link, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler,
        )
        if (link.gatt == null) events.lost(BluetoothGatt.GATT_FAILURE)
        return link
    }

    private class Link(private val events: PanelGattEvents) : BluetoothGattCallback(), PanelGattLink {
        @Volatile var gatt: BluetoothGatt? = null
        private val characteristics = ConcurrentHashMap<Int, BluetoothGattCharacteristic>()
        private val descriptors = ConcurrentHashMap<Int, BluetoothGattDescriptor>()
        private val handles = ConcurrentHashMap<BluetoothGattCharacteristic, Int>()

        override fun requestMtu() = gatt?.requestMtu(MTU) == true

        override fun discover() = gatt?.discoverServices() == true

        override fun services(): JSONArray {
            var last = 0
            return JSONArray(gatt?.services.orEmpty().map { service ->
                JSONObject().put("uuid", service.uuid.toString()).put("handle", ++last)
                    .put("characteristics", JSONArray(service.characteristics.map { characteristic ->
                        val handle = ++last
                        characteristics[handle] = characteristic
                        handles[characteristic] = handle
                        JSONObject().put("uuid", characteristic.uuid.toString()).put("handle", handle)
                            .put("properties", characteristic.properties)
                            .put("descriptors", JSONArray(characteristic.descriptors.map { descriptor ->
                                descriptors[++last] = descriptor
                                JSONObject().put("uuid", descriptor.uuid.toString()).put("handle", last)
                            }))
                    }))
            })
        }

        override fun read(handle: Int): Boolean =
            characteristics[handle]?.let { gatt?.readCharacteristic(it) } == true

        override fun write(handle: Int, value: ByteArray, response: Boolean): Boolean {
            val characteristic = characteristics[handle] ?: return false
            val gatt = gatt ?: return false
            val type = if (response) {
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            } else {
                BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return gatt.writeCharacteristic(characteristic, value, type) == BluetoothStatusCodes.SUCCESS
            }
            @Suppress("DEPRECATION")
            return with(characteristic) {
                writeType = type
                setValue(value) && gatt.writeCharacteristic(this)
            }
        }

        override fun readDescriptor(handle: Int): Boolean =
            descriptors[handle]?.let { gatt?.readDescriptor(it) } == true

        override fun writeDescriptor(handle: Int, value: ByteArray): Boolean =
            descriptors[handle]?.let { write(it, value) } == true

        override fun notify(handle: Int, on: Boolean): Boolean {
            val characteristic = characteristics[handle] ?: return false
            val configuration = characteristic.getDescriptor(CLIENT_CONFIGURATION) ?: return false
            if (gatt?.setCharacteristicNotification(characteristic, on) != true) return false
            return write(configuration, when {
                !on -> BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                characteristic.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 ->
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                else -> BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            })
        }

        private fun write(descriptor: BluetoothGattDescriptor, value: ByteArray): Boolean {
            val gatt = gatt ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return gatt.writeDescriptor(descriptor, value) == BluetoothStatusCodes.SUCCESS
            }
            @Suppress("DEPRECATION")
            return descriptor.setValue(value) && gatt.writeDescriptor(descriptor)
        }

        override fun close() {
            runCatching { gatt?.disconnect() }
            runCatching { gatt?.close() }
        }

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                events.replied(PanelGattReply(PanelGattStep.CONNECT, status))
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                events.lost(status)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.MTU, status, mtu = mtu))

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.DISCOVER, status))

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.WRITE, status))

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.WRITE_DESCRIPTOR, status))

        // Android 13 and newer call only the first of each pair, older versions only the second.
        override fun onCharacteristicRead(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int,
        ) = events.replied(PanelGattReply(PanelGattStep.READ, status, value))

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.READ, status, characteristic.value))

        override fun onDescriptorRead(
            gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int, value: ByteArray,
        ) = events.replied(PanelGattReply(PanelGattStep.READ_DESCRIPTOR, status, value))

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onDescriptorRead(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) =
            events.replied(PanelGattReply(PanelGattStep.READ_DESCRIPTOR, status, descriptor.value))

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray,
        ) {
            handles[characteristic]?.let { events.notified(it, value) }
        }

        @Deprecated("Android 12 and older")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            val value = characteristic.value?.copyOf() ?: return
            handles[characteristic]?.let { events.notified(it, value) }
        }
    }

    private companion object {
        /** The most Android asks for; the device answers with what it supports. */
        const val MTU = 517
        val CLIENT_CONFIGURATION: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
