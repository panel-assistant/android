package io.panelassistant.android.sensors

import io.panelassistant.android.metrics.RoomClimate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentalSensorPolicyTest {
    @Test fun cht8305SensorsAreActivatedWithoutPublishingLegacyValues() {
        assertEquals(
            EnvironmentalSensorUse.ACTIVATE_ONLY,
            environmentalSensorUse(hasCht8305 = true, sensorPresent = true),
        )
        assertFalse(environmentalSensorPublishes(EnvironmentalSensorUse.ACTIVATE_ONLY))
        assertFalse(environmentalSensorCapturesLive(EnvironmentalSensorUse.ACTIVATE_ONLY))
        assertTrue(environmentalSensorPublishes(EnvironmentalSensorUse.PUBLISH))
        assertTrue(environmentalSensorCapturesLive(EnvironmentalSensorUse.PUBLISH))
    }

    @Test fun cht8305AndroidFallbackCapturesLiveValuesWithoutPublishingDuplicateEntities() {
        assertEquals(
            EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK,
            environmentalSensorUse(hasCht8305 = true, sensorPresent = true, cht8305AndroidFallback = true),
        )
        assertFalse(environmentalSensorPublishes(EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK))
        assertTrue(environmentalSensorCapturesLive(EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK))
    }

    @Test fun helperClimateIsRenderedTruthfullyWhileLegacyAndroidValuesStaySuppressed() {
        val json = environmentalEndpointJson(
            EnvironmentalSensorUse.ACTIVATE_ONLY,
            androidValue = 99f,
            androidAgeSeconds = 1L,
            helperValue = 23.84,
            activationState = ActivationRegistrationState.REGISTERED,
        )

        assertEquals(
            "\"present\":true,\"value\":23.84,\"source\":\"helper\",\"activation\":\"registered\"",
            json,
        )
        assertFalse("frozen Android value must not leak into the endpoint", json.contains("99"))
    }

    @Test fun helperUnavailabilityIsExplicitAndNeverFallsBackToFrozenAndroidData() {
        val json = environmentalEndpointJson(
            EnvironmentalSensorUse.ACTIVATE_ONLY,
            androidValue = 99f,
            androidAgeSeconds = 1L,
            helperValue = null,
            activationState = ActivationRegistrationState.RETRYING,
            fallbackValue = 24.15,
        )

        assertEquals(
            "\"present\":true,\"value\":null,\"source\":\"helper\",\"activation\":\"retrying\"",
            json,
        )
    }

    @Test fun roomClimateFallbackPrefersHelperAndFallsBackToAndroidWhenHelperAbsent() {
        assertEquals(
            "\"present\":true,\"value\":23.84,\"source\":\"helper\",\"activation\":\"registered\"",
            environmentalEndpointJson(
                EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK,
                androidValue = 24.15f,
                androidAgeSeconds = 2L,
                helperValue = 23.84,
                activationState = ActivationRegistrationState.REGISTERED,
                fallbackValue = 24.15,
            ),
        )
        assertEquals(
            "\"present\":true,\"value\":24.15,\"age_s\":2,\"source\":\"android\",\"activation\":\"registered\"",
            environmentalEndpointJson(
                EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK,
                androidValue = 24.15f,
                androidAgeSeconds = 2L,
                helperValue = null,
                activationState = ActivationRegistrationState.REGISTERED,
                fallbackValue = 24.15,
            ),
        )
        assertEquals(
            "\"present\":true,\"value\":null,\"source\":\"helper\",\"activation\":\"registered\"",
            environmentalEndpointJson(
                EnvironmentalSensorUse.ROOM_CLIMATE_FALLBACK,
                androidValue = 0f,
                androidAgeSeconds = 0L,
                helperValue = null,
                activationState = ActivationRegistrationState.REGISTERED,
                fallbackValue = null,
            ),
        )
    }

    @Test fun resolveRoomClimatePrefersHelperAndValidatesAndroidFallbackBounds() {
        val helper = RoomClimate(23.84, 58.95)
        assertEquals(
            ResolvedRoomClimate(helper, RoomClimateSource.HELPER),
            resolveRoomClimate(helper, androidFallbackAllowed = true, androidTempC = 29.5f, androidHumidityPct = 40f),
        )
        assertNull(
            resolveRoomClimate(null, androidFallbackAllowed = false, androidTempC = 24.15f, androidHumidityPct = 47.8f),
        )
        assertNull(
            "uninitialized 0% humidity sentinel must be rejected with 0 C temp",
            resolveRoomClimate(null, androidFallbackAllowed = true, androidTempC = 0f, androidHumidityPct = 0f),
        )
        assertNull(
            resolveRoomClimate(null, androidFallbackAllowed = true, androidTempC = -41f, androidHumidityPct = 50f),
        )
        assertNull(
            resolveRoomClimate(null, androidFallbackAllowed = true, androidTempC = 22f, androidHumidityPct = 101f),
        )
        assertEquals(
            ResolvedRoomClimate(RoomClimate(24.15, 47.80), RoomClimateSource.ANDROID),
            resolveRoomClimate(null, androidFallbackAllowed = true, androidTempC = 24.15f, androidHumidityPct = 47.80f),
        )
    }

    @Test fun standardEnvironmentalSensorsRemainPublished() {
        assertEquals(
            EnvironmentalSensorUse.PUBLISH,
            environmentalSensorUse(hasCht8305 = false, sensorPresent = true),
        )
    }

    @Test fun absentEnvironmentalSensorsRemainAbsent() {
        listOf(false, true).forEach { hasCht8305 ->
            listOf(false, true).forEach { fallback ->
                assertEquals(
                    EnvironmentalSensorUse.ABSENT,
                    environmentalSensorUse(
                        hasCht8305 = hasCht8305,
                        sensorPresent = false,
                        cht8305AndroidFallback = fallback,
                    ),
                )
            }
        }
    }
}
