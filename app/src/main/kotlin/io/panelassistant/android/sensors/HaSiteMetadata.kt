package io.panelassistant.android.sensors

import org.json.JSONObject
import kotlin.math.round
import kotlin.math.roundToInt

data class HaSiteMetadata(
    /** Rounded to about 1.1 km at the equator; finer coordinates are never kept or used. */
    val latitude: Double,
    val longitude: Double,
    val elevationMeters: Int?,
    val timeZone: String,
    val fetchedAtEpochMs: Long,
)

/** Reads Home Assistant's site (`/api/config` shape) as Panel Assistant states it; coordinates rounded to 0.01°. */
internal object HaSiteMetadataProtocol {
    fun parse(config: JSONObject, fetchedAtEpochMs: Long): HaSiteMetadata? {
        val latitude = config.optDouble("latitude", Double.NaN)
        val longitude = config.optDouble("longitude", Double.NaN)
        if (!latitude.isFinite() || latitude !in -90.0..90.0 ||
            !longitude.isFinite() || longitude !in -180.0..180.0
        ) return null

        val elevation = config.optDouble("elevation", Double.NaN)
            .takeIf { it.isFinite() && it in -1_000.0..10_000.0 }
            ?.roundToInt()
        return HaSiteMetadata(
            latitude = roundCoordinate(latitude),
            longitude = roundCoordinate(longitude),
            elevationMeters = elevation,
            timeZone = config.optString("time_zone").trim().take(MAX_TIME_ZONE_CHARS),
            fetchedAtEpochMs = fetchedAtEpochMs,
        )
    }

    private fun roundCoordinate(value: Double): Double {
        val rounded = round(value * COORDINATE_SCALE) / COORDINATE_SCALE
        return if (rounded == -0.0) 0.0 else rounded
    }

    private const val COORDINATE_SCALE = 100.0
    private const val MAX_TIME_ZONE_CHARS = 100
}
