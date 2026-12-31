package io.panelassistant.android.http

/** Project the same explicit calibration phases used by the configuration card. */
internal object ProximityStatusBanner {
    fun titleKey(
        enabled: Boolean,
        present: Boolean,
        phase: String,
        health: String,
        active: Boolean,
        wakeReady: Boolean,
    ): String? = when {
        !enabled -> null
        active || phase == "calibrating" -> "configure.proximity.setup.calibrating"
        // The sensor reads well, but the saved calibration could not be read.
        present && phase == "source_unavailable" && health == "healthy" -> "configure.proximity.setup.unreadable"
        !present || health == "source_unavailable" || phase == "source_unavailable" || phase == "unavailable" ->
            "configure.proximity.setup.unavailable"
        wakeReady -> null
        phase == "learning" -> "configure.proximity.setup.learning"
        phase == "calibration_required" -> "configure.proximity.setup.required"
        else -> "dashboard.banner.proximity_learning.title"
    }
}
