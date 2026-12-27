package io.panelassistant.android.sensors

import kotlin.math.abs

/**
 * Projects the local proximity learner onto two independently paced fleet channels.
 *
 * The gate owns no timer or worker. Near is admitted at once; clear only after the reading has stayed clear
 * for [clearHoldMs], so a reading that flips several times a second is one presence and not a flood of history
 * rows. A caller ticks while [holdingClear], because a silent on-change source sends nothing more. Dense
 * numeric telemetry has its own interval, which sparse/on-change edges bypass because silence is part of that
 * source's evidence.
 */
internal class ProximityReportGate(
    private val clearHoldMs: Long = CLEAR_HOLD_MS,
    private val denseLevelIntervalMs: Long = DENSE_LEVEL_REPORT_INTERVAL_MS,
    private val levelDeadband: Int = LEVEL_DEADBAND,
) {
    private var initialized = false
    private var lastNear: Boolean? = null
    private var lastLevel: Int? = null
    private var lastLevelAt = UNSET_TIME
    private var clearSince = UNSET_TIME

    /** A clear reading is waiting out its hold; keep projecting until it is admitted or near returns. */
    val holdingClear: Boolean get() = clearSince != UNSET_TIME

    init {
        require(clearHoldMs >= 0L)
        require(denseLevelIntervalMs >= 0L)
        require(levelDeadband >= 0)
    }

    fun project(
        near: Boolean?,
        level: Int?,
        now: Long,
        sparseReporting: Boolean,
    ): Int {
        val available = near != null && level != null
        if (!initialized) {
            initialized = true
            acceptBoth(near, level, now)
            return BOTH
        }

        val wasAvailable = lastNear != null && lastLevel != null
        if (available != wasAvailable) {
            acceptBoth(if (available) near else null, if (available) level else null, now)
            return BOTH
        }
        if (!available) return NONE

        var mask = NONE
        if (near == lastNear) {
            clearSince = UNSET_TIME
        } else {
            if (near == false) {
                if (!holdingClear || now < clearSince) clearSince = now
                // The level belongs to the presence still shown, so it waits too.
                if (now - clearSince < clearHoldMs) return NONE
            }
            lastNear = near
            clearSince = UNSET_TIME
            mask = PRESENCE
        }

        val admittedLevel = lastLevel!!
        val levelChanged = abs(level - admittedLevel) >= levelDeadband
        val levelDue = sparseReporting || lastLevelAt == UNSET_TIME || now < lastLevelAt ||
            now - lastLevelAt >= denseLevelIntervalMs
        if (levelChanged && levelDue) {
            lastLevel = level
            lastLevelAt = now
            mask = mask or LEVEL
        }
        return mask
    }

    fun reset() {
        initialized = false
        lastNear = null
        lastLevel = null
        lastLevelAt = UNSET_TIME
        clearSince = UNSET_TIME
    }

    private fun acceptBoth(near: Boolean?, level: Int?, now: Long) {
        lastNear = near
        lastLevel = level
        lastLevelAt = if (near != null && level != null) now else UNSET_TIME
        clearSince = UNSET_TIME
    }

    companion object {
        const val NONE = 0
        const val PRESENCE = 1
        const val LEVEL = 2
        const val BOTH = PRESENCE or LEVEL
        const val CLEAR_HOLD_MS = 5_000L
        private const val DENSE_LEVEL_REPORT_INTERVAL_MS = 15_000L
        private const val LEVEL_DEADBAND = 4
        private const val UNSET_TIME = Long.MIN_VALUE
    }
}
