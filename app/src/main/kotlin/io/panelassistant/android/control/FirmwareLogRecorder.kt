package io.panelassistant.android.control

import android.util.Log
import io.panelassistant.android.platform.RootRunOutcome
import io.panelassistant.android.platform.RootShell

/**
 * The log recorder some Rockchip firmware carries (`/system/bin/abc`, the "Android bug collector"). It copies
 * Android's logs to `/data/logs` for as long as the panel runs, measured at about 130 MB a day. Android's init
 * owns it: [SWITCH] at 1 starts it and at 0 stops it.
 *
 * Firmware that runs it sets the switch back to 1 each time Android finishes starting, so the setting is applied
 * at every start rather than once. Firmware without the switch is left alone.
 */
internal class FirmwareLogRecorder(
    private val stopWanted: () -> Boolean,
    private val readSwitch: () -> String?,
    private val root: RootShell,
) {
    constructor(stopWanted: () -> Boolean) :
        this(stopWanted, DirectAppCommands().let { commands -> { commands.getprop(SWITCH) } }, Su)

    /** Whether this firmware has the recorder, as last read. */
    val present: Boolean get() = seen ?: (!read().isNullOrEmpty())

    @Volatile private var seen: Boolean? = null

    /** Service start: stop the recorder if the firmware started it. A panel whose owner keeps it is not written to. */
    @Synchronized
    fun applyAtStart() {
        if (!stopWanted() || read() != RUNNING) return
        if (write(STOPPED).applied) Log.i(TAG, "firmware log recorder stopped") else Log.w(TAG, "could not stop the firmware log recorder")
    }

    /** The owner's change, applied now: [stop] stops the recorder, otherwise it runs again. */
    @Synchronized
    fun apply(stop: Boolean): ControlApplyOutcome {
        val wanted = if (stop) STOPPED else RUNNING
        return when (read()) {
            null -> ControlApplyOutcome.FAILED
            "", wanted -> ControlApplyOutcome.APPLIED
            else -> write(wanted)
        }
    }

    private fun write(value: String): ControlApplyOutcome = when (root.runClassified("setprop $SWITCH $value")) {
        RootRunOutcome.NO_LAUNCH -> ControlApplyOutcome.UNAVAILABLE
        else -> if (read() == value) ControlApplyOutcome.APPLIED else ControlApplyOutcome.FAILED
    }

    private fun read(): String? = readSwitch()?.also { seen = it.isNotEmpty() }

    companion object {
        const val SWITCH = "persist.sys.abc_switch"

        /** By this much uptime Android has finished starting and the firmware has set the switch back to 1. */
        const val BOOT_SETTLED_MS = 5 * 60_000L

        private const val RUNNING = "1"
        private const val STOPPED = "0"
        private const val TAG = "ha-paneld/log-recorder"
    }
}
