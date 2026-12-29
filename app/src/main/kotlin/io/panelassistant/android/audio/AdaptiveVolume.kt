package io.panelassistant.android.audio

import kotlin.math.abs

/**
 * Chooses the playback gain for the assistant's replies and announcements from the room noise level.
 *
 * Replies, announcements and media share Android's music stream, so the panel volume is never changed
 * here: media stays where the owner set it (maintainer, 2026-12-04: "Replies and announcements, one
 * range, leave media"). Instead each reply or announcement plays attenuated, from [quietPercent] of the
 * panel volume in a quiet room up to the full panel volume at [loudDb] above the room's floor. That is
 * people talking nearby; running fans measured about 12 dB, a little over halfway (2026-12-27). The panel
 * volume is therefore the ceiling. No night cap (maintainer, 2026-12-04: "No night cap, leave night mode
 * for later").
 *
 * A manual change of the panel volume holds full volume until the noise moves [manualReleaseDb] from
 * where it was at the change (maintainer, 2026-12-04: "Manual change holds until noise changes
 * noticeably"); [manualReleaseDb] is twice the meter's report step, so one reported step never releases it.
 *
 * Pure state: no Android types, not thread-safe; its owner serialises every call.
 */
class AdaptiveVolume(
    private val loudDb: Int = 20,
    private val manualReleaseDb: Int = 6,
) {
    private var manualAtLevel: Int? = null

    /** The owner changed the panel volume by hand while the room read [levelDb]. */
    fun onManualChange(levelDb: Int?) {
        manualAtLevel = levelDb ?: 0
    }

    /**
     * The sensor reported [levelDb]: a move of [manualReleaseDb] from the level at a manual change ends its
     * hold now, so a room that got loud and quiet again between replies does not leave the next one held.
     * No reading (null) leaves a hold as it is.
     */
    fun onLevel(levelDb: Int?) {
        val at = manualAtLevel ?: return
        if (levelDb != null && abs(levelDb - at) >= manualReleaseDb) manualAtLevel = null
    }

    /** Gain in 0..1 for the next reply or announcement; 1 with no reading or while a manual change holds. */
    fun gain(levelDb: Int?, quietPercent: Int): Float {
        if (levelDb == null) return 1f
        onLevel(levelDb)
        if (manualAtLevel != null) return 1f
        val lo = quietPercent.coerceIn(0, 100) / 100f
        val fraction = levelDb.coerceIn(0, loudDb).toFloat() / loudDb
        return lo + (1f - lo) * fraction
    }
}
