package io.panelassistant.android.sensors

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import java.io.File

internal data class BatteryTelemetry(
    val present: Boolean,
    val level: Int,
    val scale: Int,
    val status: Int,
    val plugged: Int,
    val temperature: Int,
    val voltage: Int,
    val health: Int,
) {
    /**
     * Presence gate for battery entities:
     * - If Android says no battery is present, always false.
     * - If the device profile declares `hardware.battery`, follow it (`true` admits without
     *   plausibility filtering; `false` suppresses even stub drivers).
     * - Otherwise require plausible readings: not the Linux `test_battery` kernel driver
     *   (by sysfs supply name or its constant 50% / discharging / 2.6 °C fingerprint), a valid
     *   level/scale, and a real voltage (>= 1000 mV, rejecting 0 V batteryless stubs).
     */
    fun isRealBattery(
        profileDeclared: Boolean? = null,
        powerSupplyNames: Collection<String>? = null,
    ): Boolean {
        if (!present) return false
        if (profileDeclared != null) return profileDeclared
        if (powerSupplyNames?.any { it.equals(TEST_BATTERY_DRIVER, ignoreCase = true) } == true) return false
        if (scale <= 0 || level !in 0..scale) return false
        if (voltage < MIN_PLAUSIBLE_VOLTAGE_MV) return false
        if (isTestBatteryReading()) return false
        return true
    }

    private fun isTestBatteryReading(): Boolean =
        level * 100 == TEST_BATTERY_LEVEL_PCT * scale &&
            status == BatteryManager.BATTERY_STATUS_DISCHARGING &&
            temperature == TEST_BATTERY_TEMP_TENTHS_C

    fun value(channel: String): String? {
        if (!present) return null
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
            "battery_temperature" -> temperature.takeUnless { it == Int.MIN_VALUE }?.div(10.0)?.toString()
            "battery_health" -> healthCodes[health] ?: "unknown"
            else -> null
        }
    }

    companion object {
        const val MIN_PLAUSIBLE_VOLTAGE_MV = 1000
        const val TEST_BATTERY_DRIVER = "test_battery"
        const val TEST_BATTERY_LEVEL_PCT = 50
        const val TEST_BATTERY_TEMP_TENTHS_C = 26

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
            "battery_level", "battery_status", "external_power",
            "battery_temperature", "battery_health",
        )
    }
}

internal interface BatteryTelemetrySource {
    val snapshot: BatteryTelemetry?
    val present: Boolean?
    fun start(onChange: () -> Unit)
    fun stop()
}

/** Sticky battery state gated by profile declaration or plausibility checks. */
internal class AndroidBatteryTelemetry(
    context: Context,
    private val batteryDeclared: Boolean? = null,
    private val powerSupplyNames: () -> Set<String>? = ::readPowerSupplyNames,
) : BatteryTelemetrySource {
    private val app = context.applicationContext
    private val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)

    @Volatile override var snapshot: BatteryTelemetry? =
        if (batteryDeclared == false) null
        else runCatching { app.registerReceiver(null, filter)?.toTelemetry() }.getOrNull()
        private set

    @Volatile override var present: Boolean? =
        if (batteryDeclared == false) false
        else snapshot?.isRealBattery(batteryDeclared, powerSupplyNames())
        private set

    private var receiver: BroadcastReceiver? = null

    @Synchronized
    override fun start(onChange: () -> Unit) {
        if (batteryDeclared == false || receiver != null) return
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
        val previousPresent = present
        val next = intent.toTelemetry() ?: return false
        snapshot = next
        // Once learned, keep the entity identities through transient loss of battery readings.
        if (present != true) present = next.isRealBattery(batteryDeclared, powerSupplyNames())
        return previous != snapshot || previousPresent != present
    }

    @Synchronized
    override fun stop() {
        val listener = receiver ?: return
        receiver = null
        app.unregisterReceiver(listener)
    }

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
        fun readPowerSupplyNames(): Set<String>? = runCatching {
            File("/sys/class/power_supply").list()?.toSet()
        }.getOrNull()
    }
}
