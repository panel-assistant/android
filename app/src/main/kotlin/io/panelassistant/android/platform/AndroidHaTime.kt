package io.panelassistant.android.platform

import android.app.AlarmManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.panelassistant.android.control.DirectAppCommands
import io.panelassistant.android.control.Su
import java.util.TimeZone

internal interface HaTimePlatform {
    fun currentTimeMs(): Long
    fun timeZone(): String?
    fun supportsTimeZone(zone: String): Boolean
    fun setTime(epochAtWrite: () -> Long?): HaTimeWrite
    fun setTimeZone(zone: String, admit: () -> Boolean): HaTimeWrite
}

internal enum class HaTimeWrite { DIRECT, ROOT, UNAVAILABLE, FAILED, SKIPPED, DEFERRED }

internal class AndroidHaTime(context: Context) : HaTimePlatform {
    private val app = context.applicationContext
    private val commands = DirectAppCommands()

    override fun currentTimeMs(): Long = System.currentTimeMillis()

    override fun timeZone(): String =
        // A write can complete before Android delivers the broadcast that clears Java's default-zone cache.
        commands.getprop("persist.sys.timezone")?.takeIf { it.isNotEmpty() } ?: TimeZone.getDefault().id

    override fun supportsTimeZone(zone: String): Boolean =
        isSafeHaTimeZone(zone) && zone in availableTimeZones

    override fun setTime(epochAtWrite: () -> Long?): HaTimeWrite =
        write("android.permission.SET_TIME", "set-time", epochAtWrite, AlarmManager::setTime)

    override fun setTimeZone(zone: String, admit: () -> Boolean): HaTimeWrite {
        if (!supportsTimeZone(zone)) return HaTimeWrite.UNAVAILABLE
        return write("android.permission.SET_TIME_ZONE", "set-timezone", { zone.takeIf { admit() } }, AlarmManager::setTimeZone)
    }

    private fun <T : Any> write(
        permission: String,
        operation: String,
        valueAtWrite: () -> T?,
        apply: AlarmManager.(T) -> Unit,
    ): HaTimeWrite {
        val alarm = app.getSystemService(AlarmManager::class.java)
        var directFailed = false
        if (alarm != null && app.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            val value = valueAtWrite() ?: return HaTimeWrite.SKIPPED
            try {
                apply(alarm, value)
                return HaTimeWrite.DIRECT
            } catch (_: RuntimeException) {
                directFailed = true
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && Su.observedUsable()) {
            val written = Su.runObservedSingleAttempt {
                valueAtWrite()?.let { "/system/bin/cmd alarm $operation $it" }
            }
            return if (written) HaTimeWrite.ROOT else HaTimeWrite.FAILED
        }
        return if (directFailed) HaTimeWrite.FAILED else HaTimeWrite.UNAVAILABLE
    }
}

internal fun isSafeHaTimeZone(zone: String): Boolean =
    zone.length <= 128 && HA_TIME_ZONE.matches(zone)

private val HA_TIME_ZONE = Regex("[A-Za-z0-9_+.-]+(/[A-Za-z0-9_+.-]+)*")
private val availableTimeZones by lazy { TimeZone.getAvailableIDs().toSet() }
