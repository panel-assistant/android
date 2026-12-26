package io.panelassistant.android.control

/**
 * The backlight-brightness operations [ScreenController] needs — a seam over [BrightnessController] so the
 * never-blank screen logic can be unit-tested with a fake. Implemented by [BrightnessController].
 */
interface Backlight {
    /** Effective backlight, 0–255 (reads sysfs actual_brightness where available, else the Android setting). */
    fun getBrightness(): Int

    /** Effective backlight, 0–255, bypassing any cached reading so an outside write is judged immediately. */
    fun getFreshBrightness(): Int {
        invalidateCache()
        return getBrightness()
    }

    /** Drop any cached hardware backlight reading (e.g. after a bl_power transition). */
    fun invalidateCache() {}

    /** Remaining ms while a recent setting-changing brightness write may still be ramping; 0 when settled. */
    fun settleRemainingMs(): Long = 0L

    /** Direct hardware backlight reading (0–255), or null when hardware cannot be read directly. */
    fun readHardwareBrightness(): Int? = getFreshBrightness().takeIf { it >= 0 }

    /** Set brightness, floored at a minimum-visible level — a dim command can never blank the panel. */
    fun setBrightness(level: Int)

    /** Set the raw level with NO floor (0 allowed) — for [ScreenController]'s screen-off fallback only. */
    fun setBrightnessRaw(level: Int)

    /** The level the app commanded (the Android setting), which a vendor can leave the node away from. */
    fun getCommanded(): Int = getBrightness()

    /**
     * Step the setting off and back onto the commanded level when [stale] says it needs it, reading that
     * level as the step runs: a newer level another writer set first is the one put back, never an older one.
     * True when it stepped. A controller with its own write lock holds it across the read and the step.
     */
    fun reassertCommandedIf(stale: (commanded: Int) -> Boolean): Boolean {
        val level = getCommanded()
        if (!stale(level)) return false
        setBrightness(if (level < 255) level + 1 else level - 1)
        setBrightness(level)
        return true
    }
}
