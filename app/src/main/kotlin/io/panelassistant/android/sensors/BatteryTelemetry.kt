package io.panelassistant.android.sensors

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock

internal data class BatteryTelemetry(
    val present: Boolean,
    val level: Int,
    val scale: Int,
    val status: Int,
    val plugged: Int,
    val temperature: Int,
    val voltage: Int,
    val health: Int,
    val current: Int = Int.MIN_VALUE,
) {
    fun value(channel: String): String? {
        if (!present) return null
        val volts = voltage.takeIf { it > 0 }?.div(1000.0)
        // Android reports positive current into the battery and negative current out of it.
        val milliamps = current.takeUnless { it == Int.MIN_VALUE }?.div(1000.0)
        return when (channel) {
            "battery_level" -> if (scale > 0 && level in 0..scale) {
                (level * 100.0 / scale).toString()
            } else null
            "battery_status" -> statusCodes[status] ?: "unknown"
            "external_power" -> when {
                plugged == 0 -> "OFF"
                plugged > 0 -> "ON"
                else -> null
            }
            "power_source" -> when (plugged) {
                0 -> "none"
                BatteryManager.BATTERY_PLUGGED_AC -> "ac"
                BatteryManager.BATTERY_PLUGGED_USB -> "usb"
                BatteryManager.BATTERY_PLUGGED_WIRELESS -> "wireless"
                else -> if (plugged > 0) "other" else null
            }
            "battery_temperature" -> temperature.takeUnless { it == Int.MIN_VALUE }?.div(10.0)?.toString()
            "battery_voltage" -> volts?.toString()
            "battery_current" -> milliamps?.toString()
            "battery_health" -> healthCodes[health] ?: "unknown"
            "battery_power" -> if (volts != null && milliamps != null) {
                (volts * milliamps / 1000.0).toString()
            } else null
            else -> null
        }
    }

    companion object {
        val statusCodes = mapOf(
            BatteryManager.BATTERY_STATUS_CHARGING to "charging",
            BatteryManager.BATTERY_STATUS_DISCHARGING to "discharging",
            BatteryManager.BATTERY_STATUS_FULL to "full",
            BatteryManager.BATTERY_STATUS_NOT_CHARGING to "not_charging",
            BatteryManager.BATTERY_STATUS_UNKNOWN to "unknown",
        )
        val healthCodes = mapOf(
            BatteryManager.BATTERY_HEALTH_UNKNOWN to "unknown",
            BatteryManager.BATTERY_HEALTH_GOOD to "good",
            BatteryManager.BATTERY_HEALTH_OVERHEAT to "overheat",
            BatteryManager.BATTERY_HEALTH_DEAD to "dead",
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE to "over_voltage",
            BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE to "unspecified_failure",
            BatteryManager.BATTERY_HEALTH_COLD to "cold",
        )
        val channels = setOf(
            "battery_level", "battery_status", "external_power", "power_source",
            "battery_temperature", "battery_voltage", "battery_current", "battery_health", "battery_power",
        )
    }
}

/** Sticky battery state plus a low-rate current sample on the existing convergence pump. */
internal class AndroidBatteryTelemetry(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(BatteryManager::class.java)
    private val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

    @Volatile var snapshot = runCatching { app.registerReceiver(null, filter)?.toTelemetry() }.getOrNull()
        ?.let { if (it.present) it.copy(current = readCurrent()) else it }
        private set
    @Volatile var present: Boolean? = snapshot?.present
        private set

    private var lastCurrentRead: Long? = SystemClock.elapsedRealtime()
    private var receiver: BroadcastReceiver? = null

    @Synchronized
    fun start(onChange: () -> Unit) {
        if (receiver != null) return
        val listener = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (isInitialStickyBroadcast || intent.action != Intent.ACTION_BATTERY_CHANGED) return
                val changed = synchronized(this@AndroidBatteryTelemetry) {
                    receiver === this && update(intent)
                }
                if (changed) onChange()
            }
        }
        // ACTION_BATTERY_CHANGED is a protected system broadcast.
        val sticky = app.registerReceiver(listener, filter)
        receiver = listener
        if (sticky != null && update(sticky)) onChange()
    }

    private fun update(intent: Intent): Boolean {
        val previous = snapshot
        val next = intent.toTelemetry() ?: return false
        val samePowerState = next.present && previous?.present == true &&
            next.plugged == previous.plugged && next.status == previous.status
        if (!samePowerState) lastCurrentRead = null
        snapshot = if (samePowerState && previous != null) next.copy(current = previous.current) else next
        // Once learned, keep the entity identities through transient loss of battery readings.
        if (present != true) present = next.present
        return previous != snapshot
    }

    @Synchronized
    fun pollCurrent() {
        val currentSnapshot = snapshot ?: return
        if (receiver == null || !currentSnapshot.present) return
        val now = SystemClock.elapsedRealtime()
        if (lastCurrentRead?.let { now - it < CURRENT_INTERVAL_MS } == true) return
        lastCurrentRead = now
        snapshot = currentSnapshot.copy(current = readCurrent())
    }

    @Synchronized
    fun stop() {
        val listener = receiver ?: return
        receiver = null
        app.unregisterReceiver(listener)
    }

    private fun readCurrent(): Int = runCatching {
        manager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
    }.getOrNull() ?: Int.MIN_VALUE

    private fun Intent.toTelemetry(): BatteryTelemetry? {
        if (!hasExtra(BatteryManager.EXTRA_PRESENT)) return null
        return BatteryTelemetry(
            present = getBooleanExtra(BatteryManager.EXTRA_PRESENT, false),
            level = getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            scale = getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            status = getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN),
            plugged = getIntExtra(BatteryManager.EXTRA_PLUGGED, -1),
            temperature = getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE),
            voltage = getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1),
            health = getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN),
        )
    }

    private companion object {
        const val CURRENT_INTERVAL_MS = 60_000L
    }
}
