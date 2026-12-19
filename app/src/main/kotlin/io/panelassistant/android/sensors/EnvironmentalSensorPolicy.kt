package io.panelassistant.android.sensors

import io.panelassistant.android.metrics.RoomClimate
import java.util.Locale

internal enum class EnvironmentalSensorUse {
    ABSENT,
    PUBLISH,
    ACTIVATE_ONLY,
    ROOM_CLIMATE_FALLBACK,
}

internal enum class RoomClimateSource {
    HELPER,
    ANDROID,
}

internal data class ResolvedRoomClimate(
    val reading: RoomClimate,
    val source: RoomClimateSource,
)

/** Room climate on CHT8305 profiles is published through the helper, while its vendor kernel driver
 *  only refreshes the helper-facing input axes while Android has registered the corresponding
 *  sensors. Profiles that declare verified Android SensorManager scaling (TPA10) use
 *  [EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK] so `room_temp`/`room_humidity` fall back to
 *  SensorManager whenever the helper is absent, without publishing duplicate Android entities. */
internal fun environmentalSensorUse(
    hasCht8305: Boolean,
    sensorPresent: Boolean,
    cht8305AndroidFallback: Boolean = false,
): EnvironmentalSensorUse = when {
    !sensorPresent -> EnvironmentalSensorUse.ABSENT
    hasCht8305 && cht8305AndroidFallback -> EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK
    hasCht8305 -> EnvironmentalSensorUse.ACTIVATE_ONLY
    else -> EnvironmentalSensorUse.PUBLISH
}

internal fun environmentalSensorPublishes(use: EnvironmentalSensorUse): Boolean =
    use == EnvironmentalSensorUse.PUBLISH

internal fun environmentalSensorCapturesLive(use: EnvironmentalSensorUse): Boolean =
    use == EnvironmentalSensorUse.PUBLISH || use == EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK

/** Matches [io.panelassistant.android.metrics.MetricParse.parseCht8305] range bounds (-40..125 °C)
 *  at the HAL's 0.01-scaled centi-unit resolution and rejects non-finite values. */
internal fun validCht8305AndroidTempC(value: Float): Double? {
    if (!value.isFinite()) return null
    val centi = Math.round(value.toDouble() * 100.0)
    return if (centi in -4_000L..12_500L) centi / 100.0 else null
}

/** Matches [io.panelassistant.android.metrics.MetricParse.parseCht8305] bounds at 0.01-scaled
 *  centi-unit resolution: humidity 0 is the vendor driver's uninitialised sentinel. */
internal fun validCht8305AndroidHumidityPct(value: Float): Double? {
    if (!value.isFinite()) return null
    val centi = Math.round(value.toDouble() * 100.0)
    return if (centi in 1L..10_000L) centi / 100.0 else null
}

/** Single source-selection decision for CHT8305 room climate: helper wins whenever available;
 *  otherwise, profiles that opt into Android fallback return the coherent SensorManager pair. */
internal fun resolveRoomClimate(
    helper: RoomClimate?,
    androidFallbackAllowed: Boolean,
    androidTempC: Float,
    androidHumidityPct: Float,
): ResolvedRoomClimate? {
    if (helper != null) return ResolvedRoomClimate(helper, RoomClimateSource.HELPER)
    if (!androidFallbackAllowed) return null
    val temp = validCht8305AndroidTempC(androidTempC) ?: return null
    val humidity = validCht8305AndroidHumidityPct(androidHumidityPct) ?: return null
    return ResolvedRoomClimate(RoomClimate(temp, humidity), RoomClimateSource.ANDROID)
}

internal fun environmentalEndpointJson(
    use: EnvironmentalSensorUse,
    androidValue: Float,
    androidAgeSeconds: Long?,
    helperValue: Double?,
    activationState: ActivationRegistrationState?,
    fallbackValue: Double? = null,
): String {
    if (use == EnvironmentalSensorUse.ACTIVATE_ONLY || use == EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK) {
        val state = (activationState ?: ActivationRegistrationState.IDLE).name.lowercase(Locale.ROOT)
        val helper = helperValue?.takeIf { it.isFinite() }
        if (helper != null) {
            return "\"present\":true,\"value\":${String.format(Locale.ROOT, "%.2f", helper)},\"source\":\"helper\",\"activation\":\"$state\""
        }
        if (use == EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK) {
            val fallback = fallbackValue?.takeIf { it.isFinite() }
            if (fallback != null) {
                return "\"present\":true,\"value\":${String.format(Locale.ROOT, "%.2f", fallback)},\"age_s\":${androidAgeSeconds ?: "null"},\"source\":\"android\",\"activation\":\"$state\""
            }
        }
        return "\"present\":true,\"value\":null,\"source\":\"helper\",\"activation\":\"$state\""
    }
    if (use == EnvironmentalSensorUse.ABSENT) return "\"present\":false"
    val value = if (androidValue.isNaN()) "null" else formatSensorValue(androidValue)
    return "\"present\":true,\"value\":$value,\"age_s\":${androidAgeSeconds ?: "null"},\"source\":\"android\""
}
