package io.panelassistant.android.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import org.junit.Assert.assertThrows

class HaLinkPolicyTest {
    @Test fun httpResolutionResponsesAreBoundedBeforeTextDecoding() {
        assertTrue(HaLink.MAX_HTTP_RESPONSE_BYTES in 1L..(4L * 1024L * 1024L))
        assertEquals("{}", HaLink.readHttpBody(ByteArrayInputStream("{}".toByteArray())))
        assertThrows(ByteLimitExceeded::class.java) {
            HaLink.readHttpBody(ByteArrayInputStream(ByteArray(HaLink.MAX_HTTP_RESPONSE_BYTES.toInt() + 1)))
        }
    }

    @Test fun `resolution target retains the exact native base path and the entry`() {
        assertEquals(
            "v1:25:https://native.example/ha:01J00000000000000000000AAA",
            HaLink.resolutionTarget("  https://native.example/ha/ ", "01J00000000000000000000AAA"),
        )
    }

    @Test fun `resolution target is safe for SharedPreferences XML`() {
        val target = HaLink.resolutionTarget("https://native.example/ha", "01J00000000000000000000AAA")

        assertEquals(-1, target.indexOf('\u0000'))
    }
}
