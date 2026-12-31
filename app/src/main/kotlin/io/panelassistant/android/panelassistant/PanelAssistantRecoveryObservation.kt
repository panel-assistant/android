package io.panelassistant.android.panelassistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.panelassistant.android.kernelBootIdentity
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * What the app states about itself over its session for Panel Assistant's watches (`recovery.observe`, protocol
 * section 20.3): this boot's id, the time since boot and the activity HOME resolves to. Panel Assistant arms its
 * Shelly dashboard recovery and bounds its helper restarts with these, so a connected panel needs no ADB for them.
 *
 * The uptime is `/proc/uptime`'s first field, the one the shell reads (boot time, counting sleep; [SystemClock]'s
 * `elapsedRealtime` in the same form where the file cannot be read), and HOME is printed as
 * `cmd package resolve-activity --brief` prints it, so Panel Assistant compares either reading with the one it later
 * takes over ADB. Null when the boot id or the uptime cannot be read.
 */
internal object PanelAssistantRecoveryObservation {
    private val UPTIME = Regex("[0-9]{1,12}\\.[0-9]{2}")
    private const val MAX_HOME_LENGTH = 255

    /** The session's answer: applied with the observation, or failed when the boot id or uptime is unreadable. A
     *  read-only observation of the panel's state needs no approval in any mode. */
    fun reply(context: Context): PanelAssistantManageReply = read(context)
        ?.let { PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_APPLIED, null, it) }
        ?: PanelAssistantManageReply(PanelAssistantTransportProtocol.OUTCOME_FAILED, PanelAssistantCommandProcessor.CODE_FAILED, null)

    fun read(context: Context): JSONObject? = observe(
        bootId = ::kernelBootIdentity,
        uptime = {
            runCatching { File("/proc/uptime").readText().substringBefore(' ').trim() }.getOrNull()?.takeIf { UPTIME.matches(it) }
                ?: SystemClock.elapsedRealtime().let { String.format(Locale.ROOT, "%d.%02d", it / 1000, it % 1000 / 10) }
        },
        home = {
            context.packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
                ?.activityInfo?.let { ComponentName(it.packageName, it.name).flattenToShortString() }
        },
    )

    fun observe(bootId: () -> String?, uptime: () -> String, home: () -> String?): JSONObject? {
        val boot = runCatching { kernelBootIdentity(bootId) }.getOrNull() ?: return null
        val since = runCatching { uptime() }.getOrNull()?.takeIf { UPTIME.matches(it) && it != "0.00" } ?: return null
        // An unreadable or overlong HOME is no HOME: Panel Assistant arms nothing on it.
        val resolved = runCatching { home() }.getOrNull()?.takeIf { it.length <= MAX_HOME_LENGTH && it.all { c -> c.code in 0x21..0x7e } }
        return JSONObject()
            .put("boot_id", boot)
            .put("uptime", since)
            .put("home", resolved.orEmpty())
    }
}
