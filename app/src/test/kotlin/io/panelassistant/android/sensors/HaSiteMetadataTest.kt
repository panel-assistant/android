package io.panelassistant.android.sensors

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HaSiteMetadataTest {
    @Test fun `the site keeps rounded coordinates and elevation, and nothing else`() {
        assertEquals(
            HaSiteMetadata(51.51, -0.13, 35, "Europe/London", 1234L),
            HaSiteMetadataProtocol.parse(
                JSONObject()
                    .put("latitude", 51.507351)
                    .put("longitude", -0.127758)
                    .put("elevation", 34.6)
                    .put("time_zone", "Europe/London")
                    .put("location_name", "Exact private home name"),
                1234L,
            ),
        )
    }

    @Test fun `invalid coordinates fail closed while optional elevation may be omitted`() {
        assertNull(HaSiteMetadataProtocol.parse(JSONObject().put("latitude", 91).put("longitude", 0), 0))
        val noElevation = HaSiteMetadataProtocol.parse(
            JSONObject().put("latitude", -0.001).put("longitude", 0.001).put("elevation", "unknown"),
            0,
        )!!
        assertEquals(0.0, noElevation.latitude, 0.0)
        assertEquals(0.0, noElevation.longitude, 0.0)
        assertNull(noElevation.elevationMeters)
    }
}
